package io.github.xyz1001.pdsync.android.prepare;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Optional host test using a locally supplied APK and replacement DEX, never committed. */
public final class EmbeddedBridgeUpgradeHostTest {
    interface Checked { void run() throws Exception; }
    static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static void rejects(Checked action, String message) throws Exception {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError(message);
    }
    static void copyWithExtra(File source, File dest, String name, byte[] contents) throws Exception {
        try (ZipFile zip = new ZipFile(source); ZipOutputStream out = new ZipOutputStream(new FileOutputStream(dest))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                out.putNextEntry(new ZipEntry(entry.getName()));
                if (!entry.isDirectory()) try (InputStream in = zip.getInputStream(entry)) { in.transferTo(out); }
                out.closeEntry();
            }
            out.putNextEntry(new ZipEntry(name)); out.write(contents); out.closeEntry();
        }
    }
    static void copyReplacing(File source, File dest, String name, byte[] contents) throws Exception {
        try (ZipFile zip = new ZipFile(source); ZipOutputStream out = new ZipOutputStream(new FileOutputStream(dest))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement(); out.putNextEntry(new ZipEntry(entry.getName()));
                if (entry.getName().equals(name)) out.write(contents);
                else if (!entry.isDirectory()) try (InputStream in = zip.getInputStream(entry)) { in.transferTo(out); }
                out.closeEntry();
            }
        }
    }
    public static void main(String[] args) throws Exception {
        File base = new File(args[0]), replacement = new File(args[1]), dir = new File(args[2]);
        EmbeddedBridgeUpgrade inherited = EmbeddedBridgeUpgrade.inspect(List.of(base), replacement);
        check(inherited != null, "old runtime must be recognized structurally");
        check(!inherited.runtime.sha256.equals(ApkArchive.sha256(replacement)), "fixture is not current runtime");
        File output = new File(dir, "replacement.apk");
        ApkArchive.InjectedDex result = inherited.replaceBase(base, output, replacement, inherited.binding);
        check(result.sha256.equals(ApkArchive.sha256(replacement)), "replacement digest");
        check(inherited.verifyBasePayload(base, output, inherited.binding, result) > 0, "protected payload preserved");
        byte[] oldDex;
        try (ZipFile zip = new ZipFile(base); InputStream in = zip.getInputStream(zip.getEntry(inherited.runtime.name))) {
            oldDex = in.readAllBytes();
        }
        File extra = new File(dir, "extra.apk");
        int next = 2;
        try (ZipFile zip = new ZipFile(base)) { while (zip.getEntry("classes" + next + ".dex") != null) next++; }
        copyWithExtra(base, extra, "classes" + next + ".dex", oldDex);
        rejects(() -> EmbeddedBridgeUpgrade.inspect(List.of(extra), replacement), "multiple or non-final runtime");
        rejects(() -> EmbeddedBridgeUpgrade.inspect(List.of(base, base), replacement), "runtime in split");
        // Change one actual class descriptor to a same-length non-bridge name and repair DEX checksums.
        byte[] mixed = oldDex.clone();
        Set<String> classes = PayloadInventory.classNames(mixed);
        String owned = classes.stream().filter(s -> !s.endsWith("/SaveBridgeProvider;")).findFirst().orElseThrow();
        byte[] needle = owned.getBytes(StandardCharsets.UTF_8);
        int found = -1;
        outer: for (int i = 0; i <= mixed.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) if (mixed[i+j] != needle[j]) continue outer;
            found = i; break;
        }
        check(found >= 0, "class descriptor located"); mixed[found + 1] = 'x';
        byte[] signature = MessageDigest.getInstance("SHA-1").digest(Arrays.copyOfRange(mixed, 32, mixed.length));
        System.arraycopy(signature, 0, mixed, 12, signature.length);
        Adler32 checksum = new Adler32(); checksum.update(mixed, 12, mixed.length - 12);
        long sum = checksum.getValue(); for (int i = 0; i < 4; i++) mixed[8+i] = (byte)(sum >>> (8*i));
        check(PayloadInventory.classNames(mixed).stream().anyMatch(s -> s.startsWith("Lxo/")), "mixed class is valid DEX");
        File mixedBase = new File(dir, "mixed.apk"); copyReplacing(base, mixedBase, inherited.runtime.name, mixed);
        rejects(() -> EmbeddedBridgeUpgrade.inspect(List.of(mixedBase), replacement), "mixed game and bridge classes");
        System.out.println("Real APK isolated bridge replacement and boundary checks passed");
    }
}
