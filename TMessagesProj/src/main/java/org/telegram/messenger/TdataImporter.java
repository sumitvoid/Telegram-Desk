package org.telegram.messenger;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java Telegram Desktop (tdata) decrypter supporting both Android SAF tree URIs
 * (ACTION_OPEN_DOCUMENT_TREE) and direct filesystem paths.
 */
public class TdataImporter {

    private static final byte[] TDF_MAGIC = new byte[]{'T', 'D', 'F', '$'};
    private static final String DEFAULT_DATA_FILE = "D877F783D5D3EF8C";
    private static final int LSK_MTP_AUTHORIZATION = 0x4B;

    public static class TdataCredentials {
        public final long userId;
        public final int dcId;
        public final byte[] authKey;
        public final long authKeyId;

        public TdataCredentials(long userId, int dcId, byte[] authKey, long authKeyId) {
            this.userId = userId;
            this.dcId = dcId;
            this.authKey = authKey;
            this.authKeyId = authKeyId;
        }
    }

    public static class TdataException extends Exception {
        public TdataException(String message) {
            super(message);
        }

        public TdataException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public interface TdataSource {
        byte[] readFile(String name) throws IOException;
        boolean hasFile(String name);
    }

    private static class FileTdataSource implements TdataSource {
        private final File root;

        FileTdataSource(File dir) {
            File sub = new File(dir, "tdata");
            if (!new File(dir, "key_datas").isFile() && !new File(dir, "key_data").isFile()
                    && (new File(sub, "key_datas").isFile() || new File(sub, "key_data").isFile())) {
                this.root = sub;
            } else {
                this.root = dir;
            }
        }

        @Override
        public boolean hasFile(String name) {
            return new File(root, name).isFile();
        }

        @Override
        public byte[] readFile(String name) throws IOException {
            File f = new File(root, name);
            try (FileInputStream fis = new FileInputStream(f)) {
                return readAllBytes(fis);
            }
        }
    }

    private static class SafTdataSource implements TdataSource {
        private final ContentResolver resolver;
        private final Map<String, Uri> files = new HashMap<>();

        SafTdataSource(Context context, Uri treeUri) throws TdataException {
            this.resolver = context.getContentResolver();
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Map<String, String> dirs = new HashMap<>();
            scanDir(treeUri, rootDocId, files, dirs);

            if (!files.containsKey("key_datas") && !files.containsKey("key_data")) {
                String tdataDocId = dirs.get("tdata");
                if (tdataDocId != null) {
                    files.clear();
                    scanDir(treeUri, tdataDocId, files, new HashMap<>());
                }
            }
        }

        private void scanDir(Uri treeUri, String parentDocId, Map<String, Uri> outFiles, Map<String, String> outDirs) throws TdataException {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
            };
            try (Cursor cursor = resolver.query(childrenUri, projection, null, null, null)) {
                if (cursor == null) {
                    throw new TdataException("Unable to read selected folder");
                }
                while (cursor.moveToNext()) {
                    String docId = cursor.getString(0);
                    String name = cursor.getString(1);
                    String mime = cursor.getString(2);
                    if (name == null) {
                        continue;
                    }
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        outDirs.put(name, docId);
                    } else {
                        outFiles.put(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, docId));
                    }
                }
            } catch (SecurityException e) {
                throw new TdataException("Failed to read selected folder", e);
            }
        }

        @Override
        public boolean hasFile(String name) {
            return files.containsKey(name);
        }

        @Override
        public byte[] readFile(String name) throws IOException {
            Uri uri = files.get(name);
            if (uri == null) {
                throw new IOException("File not found: " + name);
            }
            try (InputStream is = resolver.openInputStream(uri)) {
                if (is == null) {
                    throw new IOException("Cannot open stream: " + name);
                }
                return readAllBytes(is);
            }
        }
    }

    public static TdataCredentials readFromTreeUri(Context context, Uri treeUri, String passcode) throws TdataException {
        return readFromSource(new SafTdataSource(context, treeUri), passcode);
    }

    private static class MapTdataSource implements TdataSource {
        private final Map<String, byte[]> files;

        MapTdataSource(Map<String, byte[]> files) {
            this.files = files;
        }

        @Override
        public boolean hasFile(String name) {
            return files.containsKey(name);
        }

        @Override
        public byte[] readFile(String name) throws IOException {
            byte[] data = files.get(name);
            if (data == null) {
                throw new IOException("File not found: " + name);
            }
            return data;
        }
    }

    public static TdataCredentials readFromMap(Map<String, byte[]> files, String passcode) throws TdataException {
        return readFromSource(new MapTdataSource(files), passcode);
    }

    public static TdataCredentials readFromDirectory(File dir, String passcode) throws TdataException {
        return readFromSource(new FileTdataSource(dir), passcode);
    }

    public static TdataCredentials readFromSource(TdataSource source, String passcode) throws TdataException {
        String keyFileName = source.hasFile("key_datas") ? "key_datas" : (source.hasFile("key_data") ? "key_data" : null);
        if (keyFileName == null) {
            throw new TdataException("Selected folder is not a valid tdata directory (missing key_datas)");
        }

        byte[] keyDatasPayload;
        try {
            keyDatasPayload = readTdfPayload(source.readFile(keyFileName), keyFileName);
        } catch (IOException e) {
            throw new TdataException("Failed to read " + keyFileName, e);
        }

        ByteBuffer buf = ByteBuffer.wrap(keyDatasPayload).order(ByteOrder.BIG_ENDIAN);
        byte[] salt = readQByteArray(buf);
        byte[] keyEncrypted = readQByteArray(buf);
        byte[] infoEncrypted = buf.remaining() >= 4 ? readQByteArray(buf) : new byte[0];

        byte[] passBytes = (passcode == null ? "" : passcode).getBytes(StandardCharsets.UTF_8);
        byte[] passcodeKey = createLocalKey(passBytes, salt);
        byte[] localKey = decryptLocal(keyEncrypted, passcodeKey);

        int[] indices = new int[]{0};
        if (infoEncrypted.length > 0) {
            try {
                byte[] infoPlain = decryptLocal(infoEncrypted, localKey);
                ByteBuffer infoBuf = ByteBuffer.wrap(infoPlain).order(ByteOrder.BIG_ENDIAN);
                int count = infoBuf.getInt();
                if (count > 0 && count <= 16 && infoBuf.remaining() >= count * 4) {
                    indices = new int[count];
                    for (int i = 0; i < count; i++) {
                        indices[i] = infoBuf.getInt();
                    }
                }
            } catch (Exception ignored) {
                indices = new int[]{0};
            }
        }

        for (int idx : indices) {
            String suffix = idx == 0 ? "" : String.valueOf(idx + 1);
            String dataFile = findDataFile(source, suffix);
            if (dataFile == null && idx == 0) {
                dataFile = findDataFile(source, "");
            }
            if (dataFile == null) {
                continue;
            }
            try {
                byte[] dataPayload = readTdfPayload(source.readFile(dataFile), dataFile);
                ByteBuffer dataBuf = ByteBuffer.wrap(dataPayload).order(ByteOrder.BIG_ENDIAN);
                byte[] encryptedBlock = readQByteArray(dataBuf);
                byte[] plainBlock = decryptLocal(encryptedBlock, localKey);

                ByteBuffer blockBuf = ByteBuffer.wrap(plainBlock).order(ByteOrder.BIG_ENDIAN);
                while (blockBuf.remaining() >= 4) {
                    int lskType = blockBuf.getInt();
                    if (lskType == LSK_MTP_AUTHORIZATION) {
                        return parseMtpAuthorization(unwrapMtpAuthorization(blockBuf));
                    } else {
                        break;
                    }
                }
            } catch (Exception e) {
                if (idx == 0) {
                    throw new TdataException("Failed to decrypt account data: " + e.getMessage(), e);
                }
            }
        }

        throw new TdataException("No valid Telegram account keys found in tdata");
    }

    private static String findDataFile(TdataSource source, String suffix) throws TdataException {
        String baseName = suffix.isEmpty() ? DEFAULT_DATA_FILE : tdataFileKey("data#" + suffix);
        String[] candidates = new String[]{baseName + "s", baseName, baseName + "0", baseName + "1"};
        for (String c : candidates) {
            if (source.hasFile(c)) {
                return c;
            }
        }
        return null;
    }

    private static String tdataFileKey(String name) throws TdataException {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(name.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            final char[] hex = "0123456789ABCDEF".toCharArray();
            for (int i = 0; i < 8; i++) {
                int b = digest[i] & 0xFF;
                sb.append(hex[b & 0x0F]);
                sb.append(hex[(b >> 4) & 0x0F]);
            }
            return sb.toString();
        } catch (Exception e) {
            throw new TdataException("MD5 unavailable", e);
        }
    }

    private static ByteBuffer unwrapMtpAuthorization(ByteBuffer blockBuf) throws TdataException {
        if (blockBuf.remaining() < 4) {
            throw new TdataException("Truncated MTP authorization block");
        }
        int startPos = blockBuf.position();
        int first = blockBuf.getInt();
        // Standard Telegram Desktop format wraps lskMtpAuthorization (0x4B) in a QByteArray (4-byte BE length prefix).
        if (first >= 272 && first <= blockBuf.remaining() && blockBuf.remaining() >= 12) {
            int innerStart = blockBuf.position();
            int peekUser = blockBuf.getInt();
            int peekDc = blockBuf.getInt();
            blockBuf.position(innerStart);
            boolean looksLikeFramed = (peekUser == -1 && peekDc == -1) || (peekUser > 0 && peekDc >= 1 && peekDc <= 10);
            if (looksLikeFramed) {
                byte[] inner = new byte[first];
                blockBuf.get(inner);
                return ByteBuffer.wrap(inner).order(ByteOrder.BIG_ENDIAN);
            }
        }
        // Fallback for raw (unframed) MtpAuthorization payloads.
        blockBuf.position(startPos);
        return blockBuf;
    }

    private static TdataCredentials parseMtpAuthorization(ByteBuffer buf) throws TdataException {
        if (buf.remaining() < 12) {
            throw new TdataException("Truncated MTP authorization payload");
        }
        int legacyUserId = buf.getInt();
        int legacyMainDc = buf.getInt();

        long userId;
        int mainDc;
        if (legacyUserId == -1 && legacyMainDc == -1) {
            if (buf.remaining() < 16) {
                throw new TdataException("Truncated 64-bit MTP authorization header");
            }
            userId = buf.getLong();
            mainDc = buf.getInt();
        } else {
            userId = legacyUserId & 0xFFFFFFFFL;
            mainDc = legacyMainDc;
        }

        int keysCount = buf.getInt();
        if (keysCount < 0 || keysCount > 32) {
            throw new TdataException("Invalid auth key count: " + keysCount);
        }
        byte[] mainAuthKey = null;
        for (int i = 0; i < keysCount; i++) {
            if (buf.remaining() < 260) {
                throw new TdataException("Truncated auth key entry " + i);
            }
            int dcId = buf.getInt();
            byte[] key = new byte[256];
            buf.get(key);
            if (dcId == mainDc) {
                mainAuthKey = key;
            }
        }

        if (mainAuthKey == null) {
            throw new TdataException("Auth key missing for main DC " + mainDc);
        }

        long authKeyId = computeAuthKeyId(mainAuthKey);
        return new TdataCredentials(userId, mainDc, mainAuthKey, authKeyId);
    }

    public static long computeAuthKeyId(byte[] authKey) throws TdataException {
        try {
            byte[] sha1 = MessageDigest.getInstance("SHA-1").digest(authKey);
            return ByteBuffer.wrap(sha1, 12, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        } catch (Exception e) {
            throw new TdataException("SHA-1 unavailable", e);
        }
    }

    private static byte[] readTdfPayload(byte[] raw, String name) throws TdataException {
        if (raw.length < 24 || !Arrays.equals(Arrays.copyOfRange(raw, 0, 4), TDF_MAGIC)) {
            throw new TdataException("Invalid TDF header in " + name);
        }
        int version = ByteBuffer.wrap(raw, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        byte[] payload = Arrays.copyOfRange(raw, 8, raw.length - 16);
        byte[] checksum = Arrays.copyOfRange(raw, raw.length - 16, raw.length);

        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            md5.update(payload);
            ByteBuffer tail = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            tail.putInt(payload.length);
            tail.putInt(version);
            md5.update(tail.array(), 0, 8);
            md5.update(TDF_MAGIC);
            if (!Arrays.equals(checksum, md5.digest())) {
                throw new TdataException("TDF checksum mismatch in " + name);
            }
        } catch (TdataException e) {
            throw e;
        } catch (Exception e) {
            throw new TdataException("MD5 check failed", e);
        }
        return payload;
    }

    private static byte[] readQByteArray(ByteBuffer buf) throws TdataException {
        if (buf.remaining() < 4) {
            throw new TdataException("Unexpected EOF in QDataStream");
        }
        int len = buf.getInt();
        if (len == -1) {
            return new byte[0];
        }
        if (len < 0 || len > buf.remaining()) {
            throw new TdataException("Invalid QByteArray length: " + len);
        }
        byte[] out = new byte[len];
        buf.get(out);
        return out;
    }

    private static byte[] createLocalKey(byte[] passcode, byte[] salt) throws TdataException {
        try {
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            sha512.update(salt);
            sha512.update(passcode);
            sha512.update(salt);
            byte[] hashObj = sha512.digest();

            int iterations = passcode.length > 0 ? 100_000 : 1;
            // PBKDF2WithHmacSHA512 expects char[]; encode raw bytes ISO-8859-1 or use custom PBKDF2?
            // Note: Android's SecretKeyFactory PBKDF2WithHmacSHA512 converts char[] via UTF-8,
            // which corrupts non-ASCII bytes > 0x7F. Implement RFC 2898 PBKDF2-HMAC-SHA512 directly on byte[].
            return pbkdf2HmacSha512(hashObj, salt, iterations, 256);
        } catch (Exception e) {
            throw new TdataException("Key derivation failed", e);
        }
    }

    private static byte[] pbkdf2HmacSha512(byte[] password, byte[] salt, int iterations, int dkLen) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(password, "HmacSHA512"));

        int hLen = 64;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        byte[] intBuf = new byte[4];

        for (int block = 1; block <= blocks; block++) {
            intBuf[0] = (byte) (block >>> 24);
            intBuf[1] = (byte) (block >>> 16);
            intBuf[2] = (byte) (block >>> 8);
            intBuf[3] = (byte) block;

            mac.reset();
            mac.update(salt);
            mac.update(intBuf);
            byte[] u = mac.doFinal();
            byte[] t = Arrays.copyOf(u, hLen);

            for (int i = 2; i <= iterations; i++) {
                mac.reset();
                u = mac.doFinal(u);
                for (int j = 0; j < hLen; j++) {
                    t[j] ^= u[j];
                }
            }
            System.arraycopy(t, 0, out, (block - 1) * hLen, hLen);
        }
        return Arrays.copyOf(out, dkLen);
    }

    private static byte[] decryptLocal(byte[] encrypted, byte[] localKey) throws TdataException {
        if (encrypted.length < 16 || (encrypted.length - 16) % 16 != 0) {
            throw new TdataException("Invalid encrypted block size");
        }
        byte[] msgKey = Arrays.copyOfRange(encrypted, 0, 16);
        byte[] ciphertext = Arrays.copyOfRange(encrypted, 16, encrypted.length);

        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(msgKey);
            sha1.update(localKey, 8, 32);
            byte[] sha1A = sha1.digest();

            sha1.reset();
            sha1.update(localKey, 40, 16);
            sha1.update(msgKey);
            sha1.update(localKey, 56, 16);
            byte[] sha1B = sha1.digest();

            sha1.reset();
            sha1.update(localKey, 72, 32);
            sha1.update(msgKey);
            byte[] sha1C = sha1.digest();

            sha1.reset();
            sha1.update(msgKey);
            sha1.update(localKey, 104, 32);
            byte[] sha1D = sha1.digest();

            byte[] aesKey = new byte[32];
            System.arraycopy(sha1A, 0, aesKey, 0, 8);
            System.arraycopy(sha1B, 8, aesKey, 8, 12);
            System.arraycopy(sha1C, 4, aesKey, 20, 12);

            byte[] aesIv = new byte[32];
            System.arraycopy(sha1A, 8, aesIv, 0, 12);
            System.arraycopy(sha1B, 0, aesIv, 12, 8);
            System.arraycopy(sha1C, 16, aesIv, 20, 4);
            System.arraycopy(sha1D, 0, aesIv, 24, 8);

            byte[] decrypted = aesIgeDecrypt(ciphertext, aesKey, aesIv);
            sha1.reset();
            byte[] check = sha1.digest(decrypted);
            if (!Arrays.equals(Arrays.copyOfRange(check, 0, 16), msgKey)) {
                throw new TdataException("Wrong passcode or corrupted tdata");
            }

            int dataLen = ByteBuffer.wrap(decrypted, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if (dataLen < 4 || dataLen > decrypted.length) {
                throw new TdataException("Invalid decrypted data length");
            }
            return Arrays.copyOfRange(decrypted, 4, dataLen);
        } catch (TdataException e) {
            throw e;
        } catch (Exception e) {
            throw new TdataException("Decryption failed", e);
        }
    }

    private static byte[] aesIgeDecrypt(byte[] ciphertext, byte[] key, byte[] iv) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));

        byte[] iv1 = Arrays.copyOfRange(iv, 0, 16);
        byte[] iv2 = Arrays.copyOfRange(iv, 16, 32);
        byte[] out = new byte[ciphertext.length];
        byte[] xored = new byte[16];

        for (int offset = 0; offset < ciphertext.length; offset += 16) {
            for (int i = 0; i < 16; i++) {
                xored[i] = (byte) (ciphertext[offset + i] ^ iv2[i]);
            }
            byte[] dec = cipher.doFinal(xored);
            for (int i = 0; i < 16; i++) {
                out[offset + i] = (byte) (dec[i] ^ iv1[i]);
            }
            System.arraycopy(ciphertext, offset, iv1, 0, 16);
            System.arraycopy(out, offset, iv2, 0, 16);
        }
        return out;
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[8192];
        int nRead;
        while ((nRead = is.read(data, 0, data.length)) != -1) {
            buffer.write(data, 0, nRead);
        }
        return buffer.toByteArray();
    }
}
