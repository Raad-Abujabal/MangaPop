// The updater handles exactly one release. No arbitrary path or payload is accepted for signing.
// Android APK Signature Scheme v2, one RSA PKCS#1 SHA-256 signer, minSdk 26.
// The Windows CI test signs the real embedded APK using a disposable identity and checks
// the resulting APK and signer independently with the official Android SDK apksigner.
using System;
using System.IO;
using System.Collections.Generic;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

internal static class VerifiedApk
{
    internal const string ReleaseHash = "18049016fde6f39d11b14f974e9cb4e76303f82d465af6f895f1a7bd99237667";
    internal const int ApkLength = 48414225;
    static readonly byte[] Magic = Encoding.ASCII.GetBytes("APK Sig Block 42");
    static readonly byte[] Algorithm = BitConverter.GetBytes(0x0103);

    static byte[] Join(params byte[][] fields) {
        int length = 0;
        foreach (byte[] field in fields) length = checked(length + field.Length);
        var output = new byte[length];
        int cursor = 0;
        foreach (byte[] field in fields) {
            Buffer.BlockCopy(field, 0, output, cursor, field.Length);
            cursor += field.Length;
        }
        return output;
    }

    static byte[] Field(byte[] data) { return Join(BitConverter.GetBytes(data.Length), data); }
    static byte[] Pair(int type, byte[] data) {
        return Join(BitConverter.GetBytes(4L + data.Length), BitConverter.GetBytes(type), data);
    }

    internal static string Hash(string path) {
        using (var stream = File.OpenRead(path))
        using (var hash = SHA256.Create())
            return BitConverter.ToString(hash.ComputeHash(stream)).Replace("-", "").ToLowerInvariant();
    }

    // X509Certificate2.GetPublicKey() returns the encoded subjectPublicKey BIT STRING contents.
    static byte[] Der(byte tag, byte[] value) {
        if (value.Length < 256 || value.Length > 65535) throw new InvalidDataException();
        return Join(new byte[] { tag, 0x82, (byte)(value.Length >> 8), (byte)value.Length }, value);
    }
    static byte[] SubjectPublicKeyInfo(X509Certificate2 cert) {
        if (cert.GetKeyAlgorithm() != "1.2.840.113549.1.1.1") throw new CryptographicException();
        var rsaId = new byte[] {0x30,0x0d,0x06,0x09,0x2a,0x86,0x48,0x86,0xf7,0x0d,1,1,1,5,0};
        return Der(0x30, Join(rsaId, Der(3, Join(new byte[1], cert.GetPublicKey()))));
    }

    static void Chunks(List<byte[]> hashes, byte[] data, int start, int end) {
        const int chunkSize = 1024 * 1024;
        var buffer = new byte[chunkSize + 5];
        buffer[0] = 0xa5;
        using (var sha = SHA256.Create()) {
            for (int offset = start; offset < end; offset += chunkSize) {
                int len = Math.Min(chunkSize, end - offset);
                Buffer.BlockCopy(BitConverter.GetBytes(len), 0, buffer, 1, 4);
                Buffer.BlockCopy(data, offset, buffer, 5, len);
                hashes.Add(sha.ComputeHash(buffer, 0, len + 5));
            }
        }
    }

    internal static void SignEmbedded(string output, X509Certificate2 cert) {
        byte[] data;
        using (var stream = typeof(VerifiedApk).Assembly.GetManifestResourceStream("MangaPop.apk"))
        using (var reader = new BinaryReader(stream)) data = reader.ReadBytes(ApkLength + 1);
        using (var sha = SHA256.Create()) {
            string digest = BitConverter.ToString(sha.ComputeHash(data)).Replace("-", "").ToLowerInvariant();
            if (digest != ReleaseHash || !BitConverter.IsLittleEndian || data.Length != ApkLength)
                throw new InvalidDataException();
        }
        int end = data.Length - 22;
        int cd = BitConverter.ToInt32(data, end + 16);
        int start = cd - 8 - checked((int)BitConverter.ToInt64(data, cd - 24));
        if (start != 48332728 || cd != 48340920 || BitConverter.ToInt32(data, end) != 0x06054b50 ||
            BitConverter.ToInt32(data, cd) != 0x02014b50 || BitConverter.ToInt64(data, start) != cd - start - 8 ||
            Encoding.ASCII.GetString(data, cd - 16, 16) != "APK Sig Block 42") throw new InvalidDataException();

        var chunks = new List<byte[]>();
        Chunks(chunks, data, 0, start);
        Chunks(chunks, data, cd, end);
        Buffer.BlockCopy(BitConverter.GetBytes(start), 0, data, end + 16, 4);
        Chunks(chunks, data, end, data.Length);
        byte[] content;
        using (var sha = SHA256.Create())
            content = sha.ComputeHash(Join(new byte[] {0x5a}, BitConverter.GetBytes(chunks.Count), Join(chunks.ToArray())));
        byte[] signed = Join(Field(Field(Join(Algorithm, Field(content)))), Field(Field(cert.RawData)), Field(new byte[0]));
        byte[] sig;
        using (RSA rsa = cert.GetRSAPrivateKey()) {
            if (rsa == null || rsa.KeySize < 2048) throw new CryptographicException();
            sig = rsa.SignData(signed, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        }
        using (RSA pub = cert.GetRSAPublicKey()) {
            if (!pub.VerifyData(signed, sig, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1))
                throw new CryptographicException();
        }
        byte[] signer = Join(Field(signed), Field(Field(Join(Algorithm, Field(sig)))), Field(SubjectPublicKeyInfo(cert)));
        byte[] v2 = Pair(0x7109871a, Field(Field(signer)));
        int padding = (4096 - (v2.Length + 32 + 12) % 4096) % 4096;
        byte[] pairs = Join(v2, Pair(0x42726577, new byte[padding]));
        byte[] size = BitConverter.GetBytes(pairs.LongLength + 24);
        byte[] block = Join(size, pairs, size, Magic);
        Buffer.BlockCopy(BitConverter.GetBytes(start + block.Length), 0, data, end + 16, 4);
        using (var result = new FileStream(output, FileMode.CreateNew, FileAccess.Write)) {
            result.Write(data, 0, start);
            result.Write(block, 0, block.Length);
            result.Write(data, cd, data.Length - cd);
        }
    }
}
