using System;
using System.IO;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

sealed class FixturePhone : Phone {
    const string Old = "dd925f41571872a4980b5947ae56e7eb364678a2ca99e7b25e76cd9e99ed2e24";
    readonly string test, hash;
    public int installs;
    public FixturePhone(string scenario, string expected) : base(null) { test=scenario; hash=expected; }
    protected override string Call(string cmd) {
        if (cmd=="devices") return "List of devices attached\r\nfixture\tdevice\r\n" +
            (test=="multiple" ? "second\tdevice\r\n" : "");
        if (cmd=="shell getprop ro.product.model") return test=="other" ? "other" : "Infinix X6853";
        if (cmd.StartsWith("shell dumpsys package ")) return "versionCode=27 minSdk=26\nversionName=2.1.0\nfirstInstallTime=" +
            (installs>0 && test=="changed" ? "changed" : "same");
        if (cmd.StartsWith("shell pm path ")) return "package:/data/app/~~example/installed-1_2==/base.apk";
        if (cmd.StartsWith("shell sha256sum ")) return
            (installs>0 || test=="same" ? hash : test=="unknown" ? new string('0',64) : Old) + "  base.apk";
        if (cmd.StartsWith("shell dumpsys activity services ")) return test=="active" ? "ScreenCaptureService" : "";
        if (cmd.StartsWith("install -r ")) {
            installs++;
            return test=="failed" ? "Failure" : "Success";
        }
        throw new Exception("Unexpected ADB command");
    }
}

internal static class Check {
    public static void Main(string[] args) {
        string output=args[1];
        using (var cert=new X509Certificate2(args[0], Environment.GetEnvironmentVariable("TEST_PASS"),X509KeyStorageFlags.EphemeralKeySet)) {
            VerifiedApk.SignEmbedded(output,cert);
            using (var sha=SHA256.Create())
                File.WriteAllText(args[2], BitConverter.ToString(sha.ComputeHash(cert.RawData)).Replace("-","").ToLowerInvariant());
            string copy = output+".repeat";
            VerifiedApk.SignEmbedded(copy,cert);
            if (VerifiedApk.Hash(copy)!=VerifiedApk.Hash(output)) throw new Exception("Unstable local signing");
            File.Delete(copy);
        }
        string hash=VerifiedApk.Hash(output);
        foreach (var test in new[] {"multiple","other","active","unknown","same","failed","changed","success"}) {
            var phone = new FixturePhone(test,hash);
            try {
                if (!phone.CheckPhone() || phone.Apply(output)!=(test=="success") || (test!="success" && test!="same"))
                    throw new Exception("Unexpected success " + test);
            } catch (StopUpdate) {
                if (test=="success" || test=="same") throw;
            }
            if (phone.installs != ((test=="success" || test=="failed" || test=="changed")?1:0))
                throw new Exception("Install guard failed " + test);
            Console.WriteLine("PASS " + test);
        }
    }
}
