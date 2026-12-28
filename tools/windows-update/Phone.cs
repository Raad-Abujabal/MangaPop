using System;
using System.Diagnostics;
using System.IO;
using System.Text.RegularExpressions;

internal sealed class StopUpdate : Exception {
    public StopUpdate(string text) : base(text) { }
}

internal class Phone {
    const string Package = "com.raad.mangatranslator.perf";
    const string First = "d83c932d5b605162b914cdc73ede99e7f4c8eeb8da6374de7c388a99c8a3d2c9";
    const string Second = "4c73f3f99b4ada15e740ccfb9db2e13e4f60aa9082a5dccdd31c9907dff39d3b";
    const string Third = "dd925f41571872a4980b5947ae56e7eb364678a2ca99e7b25e76cd9e99ed2e24";
    readonly string adb;
    string serial;
    string before;
    string originalTime;

    public Phone(string executable) { adb = executable; }

    public static string FindAdb() {
        string profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        string[] standard = {Path.Combine(profile, @"Downloads\AndroidTools\platform-tools"),
            Path.Combine(local, @"Android\Sdk\platform-tools")};
        string[] paths = (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';');
        foreach (var collection in new[] {standard, paths}) {
            foreach (string raw in collection) {
                try {
                    var dir = raw.Trim(' ', '"');
                    if (!Regex.IsMatch(dir, @"^[A-Za-z]:\\")) continue;
                    string full = Path.GetFullPath(Path.Combine(dir, "adb.exe"));
                    if (File.Exists(full)) return full;
                } catch (ArgumentException) { } catch (IOException) { } catch (NotSupportedException) { }
            }
        }
        return null;
    }

    protected virtual string Call(string command) {
        string args = serial == null ? command : "-s " + serial + " " + command;
        var start = new ProcessStartInfo(adb, args) {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true,
            RedirectStandardError = true, WorkingDirectory = Path.GetDirectoryName(adb)
        };
        using (var p = Process.Start(start)) {
            var stdout = p.StandardOutput.ReadToEndAsync();
            var stderr = p.StandardError.ReadToEndAsync();
            if (!p.WaitForExit(90000)) {
                try { p.Kill(); } catch (InvalidOperationException) { }
                throw new StopUpdate("انتهت مهلة الاتصال. تأكد من حالة التطبيق على الهاتف قبل إعادة المحاولة.");
            }
            string text = stdout.Result + "\n" + stderr.Result;
            if (text.Contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") || text.Contains("signatures do not match"))
                throw new StopUpdate("التوقيع لا يطابق نسخة الهاتف. استخدم مجلد التوقيع الأصلي ولا تحذف التطبيق.");
            if (text.Contains("INSTALL_FAILED_USER_RESTRICTED"))
                throw new StopUpdate("الهاتف منع التثبيت. افتح قفل الشاشة وراجع طلب الموافقة على الهاتف.");
            if (text.Contains("INSTALL_FAILED_INSUFFICIENT_STORAGE"))
                throw new StopUpdate("لا توجد مساحة كافية للتحديث على الهاتف.");
            if (p.ExitCode != 0)
                throw new StopUpdate("تعذر تنفيذ أمر الهاتف. أعد توصيله وافتح قفل الشاشة ثم تحقق من النسخة المثبتة.");
            return stdout.Result.Trim();
        }
    }

    string CurrentHash() {
        string path = Call("shell pm path " + Package);
        if (!Regex.IsMatch(path, @"\Apackage:/data/app/[-+~=_a-zA-Z0-9./]+/base\.apk\z"))
            throw new StopUpdate("لم أعثر على نسخة الاختبار المطلوبة. استخدم هذه الأداة فقط مع نسخة 2.1.0 المحلية.");
        string hash = Call("shell sha256sum " + path.Substring(8)).Split(' ')[0];
        if (!Regex.IsMatch(hash, "^[0-9a-f]{64}$")) throw new StopUpdate("لم أتمكن من التحقق من ملف الهاتف.");
        return hash;
    }

    string FirstInstall() {
        string info = Call("shell dumpsys package " + Package);
        var time = Regex.Match(info, @"firstInstallTime=([^\r\n]+)");
        if (!time.Success || !info.Contains("versionName=2.1.0") || !info.Contains("versionCode=27 "))
            throw new StopUpdate("هذه الأداة مخصصة لنسخة الاختبار 2.1.0 فقط. لن يتم استبدال أي إصدار آخر.");
        return time.Groups[1].Value.Trim();
    }

    public bool CheckPhone() {
        serial = null;
        var devices = Regex.Matches(Call("devices"), @"(?m)^([A-Za-z0-9_.-]+)[ \t]+device[ \t]*\r?$");
        if (devices.Count != 1)
            throw new StopUpdate("وصّل هاتفًا واحدًا عبر سلك USB، وافتح قفله ووافق على تصحيح USB من الهاتف.");
        serial = devices[0].Groups[1].Value;
        if (!Call("shell getprop ro.product.model").Contains("X6853"))
            throw new StopUpdate("الهاتف المتصل مختلف. هذه الأداة مخصصة لهاتف Infinix X6853.");
        originalTime = FirstInstall();
        before = CurrentHash();
        if (before == VerifiedApk.ReleaseHash) return false;
        if (Call("shell dumpsys activity services " + Package).Contains("ScreenCaptureService"))
            throw new StopUpdate("أوقف الترجمة من داخل MangaPop، ثم اضغط على زر التحديث مرة ثانية.");
        return true;
    }

    public bool Apply(string signedPath) {
        if (serial == null || before == null) throw new InvalidOperationException();
        string newHash = VerifiedApk.Hash(signedPath);
        if (CurrentHash() != before || FirstInstall() != originalTime)
            throw new StopUpdate("تغيّرت نسخة الهاتف أثناء الفحص. أوقفنا العملية.");
        if (before == newHash) return false;
        if (before != First && before != Second && before != Third)
            throw new StopUpdate("ملف الهاتف مختلف عن النسخ التجريبية المعروفة. لن يتم استبداله.");
        if (!Call("install -r \"" + signedPath + "\"").Contains("Success"))
            throw new StopUpdate("لم يؤكد أندرويد التثبيت. احتفظ بالنسخة الحالية ولا تحذفها.");
        if (CurrentHash() != newHash || FirstInstall() != originalTime)
            throw new StopUpdate("انتهى التثبيت، لكن تعذر تأكيد التحديث. افحص التطبيق على الهاتف.");
        return true;
    }
}
