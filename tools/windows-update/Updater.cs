using System;
using System.Drawing;
using System.IO;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Threading.Tasks;
using System.Windows.Forms;

internal sealed class Updater : Form
{
    private readonly Label result = new Label();
    private readonly Button install = new Button();
    private readonly Button save = new Button();
    private readonly string temp = Path.Combine(Path.GetTempPath(), "MangaPop-" + Guid.NewGuid().ToString("N"));
    private readonly string signed;
    private bool busy;

    [STAThread]
    static void Main() {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new Updater());
    }
    Updater() {
        signed = Path.Combine(temp, "MangaPop-2.1.0.apk");
        Text = "MangaPop 2.1.0";
        BackColor = Color.FromArgb(245, 249, 249);
        Font = new Font("Segoe UI", 11f);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96, 96);
        ClientSize = new Size(560, 370);
        MaximizeBox = false;
        FormBorderStyle = FormBorderStyle.FixedDialog;
        StartPosition = FormStartPosition.CenterScreen;
        var heading = new Label {
            Text = "تحديث مانجا بوب  2.1.0",
            RightToLeft = RightToLeft.Yes, TextAlign = ContentAlignment.MiddleLeft,
            Font = new Font("Segoe UI", 19f, FontStyle.Bold), ForeColor = Color.FromArgb(12,51,64)
        };
        heading.SetBounds(24, 12, 510, 53);
        var intro = new Label {
            Text = "وصّل هاتف Infinix بالكمبيوتر الأصلي وأوقف الترجمة مؤقتًا. سيُستخدم توقيع نسختك من هذا الكمبيوتر فقط. لا تُرسل الأداة ملفات التوقيع عبر الإنترنت.",
            RightToLeft = RightToLeft.Yes, TextAlign = ContentAlignment.MiddleLeft
        };
        intro.SetBounds(24, 70, 510, 82);
        result.SetBounds(24, 162, 512, 110);
        result.BackColor = Color.White;
        result.Padding = new Padding(13);
        result.RightToLeft = RightToLeft.Yes;
        result.TextAlign = ContentAlignment.MiddleLeft;
        result.ForeColor = Color.FromArgb(12, 80, 72);
        result.Text = "اضغط على زر التحديث. ستظهر النتيجة هنا.";
        install.Text = "تحديث الهاتف";
        install.SetBounds(282,296,254,50);
        install.FlatStyle = FlatStyle.Flat;
        install.BackColor = Color.FromArgb(0,99,87);
        install.ForeColor = Color.White;
        install.Click += Start;
        save.Text = "حفظ نسخة APK";
        save.SetBounds(24,296,236,50);
        save.Enabled = false;
        save.Click += Save;
        Controls.AddRange(new Control[] {heading,intro,result,install,save});
    }

    static bool IdentityExists(string dir) {
        return File.Exists(Path.Combine(dir, "MangaPop-perf.p12")) &&
               File.Exists(Path.Combine(dir, "local-pass"));
    }
    string ChooseIdentity() {
        const string relative = @"Codex\2026-12-28\mangapop-deep-performance-optimization-real-device\signing-local";
        string docs = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
        string profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        foreach (string candidate in new [] {Path.Combine(docs, relative), Path.Combine(profile, "Documents", relative)}) {
            if (Path.IsPathRooted(candidate) && !candidate.StartsWith(@"\\") && IdentityExists(candidate))
                return candidate;
        }
        var answer = MessageBox.Show(this,
            "ملفات التوقيع غير موجودة في حساب ويندوز الحالي. إذا كنت على جهاز آخر، ارجع إلى الكمبيوتر والحساب الأصليين. هل تعرف مكان مجلد signing-local وتريد اختياره؟",
            "MangaPop", MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2,
            MessageBoxOptions.RightAlign | MessageBoxOptions.RtlReading);
        if (answer == DialogResult.Yes) {
            using (var d = new FolderBrowserDialog()) {
                d.Description = "اختر مجلد signing-local الأصلي على هذا الكمبيوتر";
                d.ShowNewFolderButton = false;
                d.SelectedPath = docs;
                if (d.ShowDialog(this) == DialogResult.OK && !d.SelectedPath.StartsWith(@"\\") && IdentityExists(d.SelectedPath))
                    return d.SelectedPath;
            }
        }
        throw new StopUpdate("يلزم الكمبيوتر الذي ثُبّتت منه النسخة أول مرة. ملف التوقيع غير متاح هنا. لم يتم تغيير التطبيق.");
    }
    void Problem(string text) {
        result.ForeColor = Color.FromArgb(150,53,28);
        result.Text = text;
        install.Text = "إعادة المحاولة";
    }
    void Cleanup() {
        try {
            if (File.Exists(signed)) File.Delete(signed);
            if (Directory.Exists(temp)) Directory.Delete(temp, false);
        } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }
    async void Start(object sender, EventArgs args) {
        if (busy) return;
        busy = true;
        install.Enabled = false;
        save.Enabled = false;
        bool finished = false;
        try {
            result.ForeColor = Color.FromArgb(12,80,72);
            result.Text = "جارٍ فحص اتصال الهاتف ونسخة التطبيق…";
            string adb = Phone.FindAdb();
            if (adb == null) throw new StopUpdate("تعذر العثور على ADB. شغّل الأداة على الكمبيوتر الذي كان يتصل بهاتفك.");
            var phone = new Phone(adb);
            if (!await Task.Run(() => phone.CheckPhone())) {
                result.Text = "نسخة GitHub المطلوبة مثبّتة على الهاتف بالفعل.";
                finished = true;
                return;
            }
            string dir = ChooseIdentity();
            result.Text = "جارٍ تجهيز النسخة بتوقيعك المحلي…";
            await Task.Run(() => {
                Cleanup();
                Directory.CreateDirectory(temp);
                using (var cert = new X509Certificate2(Path.Combine(dir,"MangaPop-perf.p12"),
                       File.ReadAllText(Path.Combine(dir,"local-pass")).Trim(), X509KeyStorageFlags.EphemeralKeySet)) {
                    VerifiedApk.SignEmbedded(signed, cert);
                }
            });
            result.Text = "جارٍ تثبيت التحديث والتحقق من النسخة. لا تفصل الهاتف.";
            bool updated = await Task.Run(() => phone.Apply(signed));
            result.Text = updated ? "تم التحديث بنجاح وتحققنا من النسخة المثبّتة. افتح مانجا بوب على الهاتف." :
                                    "آخر تحديث مثبّت على الهاتف بالفعل. لا تحتاج إلى تثبيت آخر.";
            finished = true;
            save.Enabled = true;
        } catch (StopUpdate e) { Problem(e.Message); }
        catch (CryptographicException) { Problem("تعذر استخدام شهادة التوقيع الأصلية. تأكد من حساب ويندوز. لا تحذف مانجا بوب."); }
        catch (InvalidDataException) { Problem("تعذر التحقق من ملف التحديث. حمّل الأداة من صفحة الإصدار مجددًا."); }
        catch (UnauthorizedAccessException) { Problem("ملفات التوقيع غير متاحة لحساب ويندوز الحالي. استخدم حساب التثبيت الأصلي."); }
        catch (Exception e) { Problem("لم يتأكد التحديث. احتفظ بالتطبيق. سبب التوقف هو " + e.GetType().Name); }
        finally {
            busy = false;
            install.Enabled = !finished;
            if (finished) install.Text = "اكتمل التحقق";
        }
    }
    void Save(object sender, EventArgs args) {
        using (var d = new SaveFileDialog { FileName="MangaPop-2.1.0.apk", Filter="Android APK|*.apk", OverwritePrompt=true }) {
            if (d.ShowDialog(this) != DialogResult.OK) return;
            try {
                File.Copy(signed,d.FileName,true);
                result.Text = "تم حفظ ملف APK بتوقيعك المحلي. لا تشارك ملفات التوقيع مع أي شخص.";
            } catch (Exception) { result.Text = "تعذر الحفظ في هذا المجلد. اختر مكانًا آخر للملف."; }
        }
    }
    protected override void OnFormClosing(FormClosingEventArgs e) {
        if (busy && e.CloseReason == CloseReason.UserClosing) e.Cancel = true;
        base.OnFormClosing(e);
    }
    protected override void OnFormClosed(FormClosedEventArgs e) {
        Cleanup();
        base.OnFormClosed(e);
    }
}
