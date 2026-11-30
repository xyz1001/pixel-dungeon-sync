package io.github.xyz1001.pdsync.android;

import pdsync.i18n.AndroidMessages;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Bundle;
import io.github.xyz1001.pdsync.android.prepare.GamePreparationService;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/* loaded from: classes.dex */
public final class PackageTrust {
    public static final String ACCESS_BRIDGE = "io.github.xyz1001.pdsync.android.ACCESS_BRIDGE";
    private static final String META = "io.github.xyz1001.pdsync.";

    private PackageTrust() {
    }

    public static PackageInfo installed(Context context, String str) throws PackageManager.NameNotFoundException {
        return context.getPackageManager().getPackageInfo(str, signingFlags() | PackageManager.GET_META_DATA);
    }

    /** Request current APK signers using the platform API available on this device. */
    @SuppressWarnings("deprecation")
    public static int signingFlags() {
        return Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    }

    /** Never use certificate history as a substitute for the currently installed APK signer. */
    @SuppressWarnings("deprecation")
    public static Signature[] currentSigners(PackageInfo packageInfo) {
        if (packageInfo == null) throw new SecurityException(AndroidMessages.PACKAGE_TRUST_01.text());
        Signature[] signatures = Build.VERSION.SDK_INT >= 28
                ? Api28.currentSigners(packageInfo) : packageInfo.signatures;
        if (signatures == null || signatures.length == 0) throw new SecurityException(AndroidMessages.PACKAGE_TRUST_01.text());
        for (Signature signature : signatures) {
            if (signature == null) throw new SecurityException(AndroidMessages.PACKAGE_TRUST_01.text());
        }
        return signatures.clone();
    }

    public static String signer(PackageInfo packageInfo) throws Exception {
        Signature[] apkContentsSigners = currentSigners(packageInfo);
        if (apkContentsSigners.length != 1 || (Build.VERSION.SDK_INT >= 28 && Api28.hasMultipleSigners(packageInfo))) {
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_01.text());
        }
        return hex(MessageDigest.getInstance("SHA-256").digest(apkContentsSigners[0].toByteArray()));
    }

    @SuppressWarnings("deprecation")
    public static long versionCode(PackageInfo packageInfo) {
        return Build.VERSION.SDK_INT >= 28 ? Api28.versionCode(packageInfo) : (packageInfo.versionCode & 0xffffffffL);
    }

    /** Isolate new framework references so API 26 never resolves SigningInfo. */
    @android.annotation.TargetApi(28)
    private static final class Api28 {
        static Signature[] currentSigners(PackageInfo info) {
            return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        }

        static boolean hasMultipleSigners(PackageInfo info) {
            return info.signingInfo.hasMultipleSigners();
        }

        static long versionCode(PackageInfo info) {
            return info.getLongVersionCode();
        }
    }

    public static void requireBridge(Context context, String str) throws Exception {
        requireBridge(context, SyncRuntime.requirePreparedGame(context), str);
    }

    public static void requireBridge(Context context, GamePreparationService.PreparedPair preparedPair, String str) throws Exception {
        requireBridgeForExchange(context, preparedPair, str);
    }

    static void requireBridgeForExchange(Context context, GamePreparationService.PreparedPair preparedPair, String str) throws Exception {
        if (preparedPair == null || !preparedPair.embeddedBridge()) {
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_02.text());
        }
        requireEmbeddedBridge(context, preparedPair, str);
    }

    /** First-page metadata gate: deliberately excludes receipt/APK hashing and key access. */
    static void requireBridgeForAccess(Context context, GamePreparationService.PreparedPair pair) throws Exception {
        if (pair == null || !pair.embeddedBridge())
            throw new SecurityException(AndroidMessages.BRIDGE_CLIENT_04.text());
        InstalledBridgeBinding binding = InstalledBridgeResolver.resolve(context, pair.gamePackage);
        if (binding == null || !pair.gamePackage.equals(pair.bridgeHostPackage)
                || !pair.authority.equals(binding.authority) || !pair.originIdentity.equals(binding.originIdentity)
                || !pair.namespaceId.equals(binding.namespaceId)
                || !pair.sourceApkSetSha256.equals(binding.sourceApkSetSha256)
                || !pair.bridgeRuntimeVersion.equals(binding.bridgeRuntimeVersion)
                || !pair.signingCertificateSha256.equalsIgnoreCase(binding.signingCertificateSha256))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_12.text());
    }

    private static void requireEmbeddedBridge(Context context, GamePreparationService.PreparedPair pair, String localSigner) throws Exception {
        new GamePreparationService(context).validatePrepared(pair);
        if (localSigner == null || !localSigner.matches("[a-fA-F0-9]{64}")
                || !localSigner.equalsIgnoreCase(pair.signingCertificateSha256))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_13.text());
        PackageManager pm = context.getPackageManager();
        PackageInfo game = installed(context, pair.gamePackage);
        PackageInfo main = installed(context, context.getPackageName());
        if (!signer(game).equalsIgnoreCase(localSigner)
                || !apkSetSha256(installedApks(game)).equals(apkSetSha256(pair.gameApks)))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_14.text());
        if (!"io.github.xyz1001.pdsync.android".equals(context.getPackageName())
                || game.applicationInfo == null || main.applicationInfo == null
                || game.applicationInfo.uid == main.applicationInfo.uid
                || game.sharedUserId != null || main.sharedUserId != null
                || !solePackage(pm.getPackagesForUid(game.applicationInfo.uid), pair.gamePackage)
                || !solePackage(pm.getPackagesForUid(main.applicationInfo.uid), context.getPackageName()))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_15.text());
        String authority = "io.github.xyz1001.pdsync.embedded.g" + pair.originIdentity.substring(0, 32) + ".files";
        ProviderInfo provider = pm.resolveContentProvider(pair.authority, 0);
        if (!pair.gamePackage.equals(pair.bridgeHostPackage) || !authority.equals(pair.authority)
                || provider == null || !pair.authority.equals(provider.authority)
                || !pair.gamePackage.equals(provider.packageName)
                || !"io.github.xyz1001.pdsync.bridge.SaveBridgeProvider".equals(provider.name)
                || !(pair.gamePackage + ":pdsync_bridge").equals(provider.processName)
                || !provider.enabled || provider.applicationInfo == null || !provider.applicationInfo.enabled
                || provider.applicationInfo.uid != game.applicationInfo.uid
                || !provider.exported || provider.grantUriPermissions
                || !emptyPermission(provider.readPermission) || !emptyPermission(provider.writePermission))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_16.text());
        Bundle metadata = game.applicationInfo.metaData;
        if (metadata == null || !"embedded-v1".equals(metadata.getString(META + "BRIDGE_MODE"))
                || !"1".equals(pair.bridgeRuntimeVersion)
                || !pair.bridgeRuntimeVersion.equals(metadata.getString(META + "BRIDGE_RUNTIME_VERSION"))
                || !pair.gamePackage.equals(metadata.getString(META + "BOUND_GAME_PACKAGE"))
                || !pair.originIdentity.equals(metadata.getString(META + "BOUND_ORIGIN_IDENTITY"))
                || !pair.namespaceId.equals(metadata.getString(META + "BOUND_NAMESPACE_ID"))
                || !pair.sourceApkSetSha256.equals(metadata.getString(META + "BOUND_SOURCE_APK_SHA256")))
            throw new SecurityException(AndroidMessages.PACKAGE_TRUST_17.text());
    }

    private static boolean solePackage(String[] packages, String expected) {
        return packages != null && packages.length == 1 && expected.equals(packages[0]);
    }

    private static boolean emptyPermission(String permission) {
        return permission == null || permission.isEmpty();
    }

    public static List<File> installedApks(PackageInfo packageInfo) throws IOException {
        if (packageInfo.applicationInfo == null || packageInfo.applicationInfo.sourceDir == null) {
            throw new IOException(AndroidMessages.PACKAGE_TRUST_18.text());
        }
        ArrayList arrayList = new ArrayList();
        arrayList.add(new File(packageInfo.applicationInfo.sourceDir));
        if (packageInfo.applicationInfo.splitSourceDirs != null) {
            for (String str : packageInfo.applicationInfo.splitSourceDirs) {
                if (str == null) {
                    throw new IOException(AndroidMessages.PACKAGE_TRUST_19.text());
                }
                arrayList.add(new File(str));
            }
        }
        return arrayList;
    }

    public static String apkSetSha256(List<File> list) throws Exception {
        if (list == null || list.isEmpty()) {
            throw new IOException(AndroidMessages.PACKAGE_TRUST_20.text());
        }
        ArrayList arrayList = new ArrayList();
        Iterator<File> it = list.iterator();
        while (it.hasNext()) {
            arrayList.add(sha256(it.next()));
        }
        return ApkSetIdentity.digest(arrayList);
    }

    public static String sha256(File file) throws Exception {
        MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
        FileInputStream fileInputStream = new FileInputStream(file);
        try {
            byte[] bArr = new byte[65536];
            while (true) {
                int i = fileInputStream.read(bArr);
                if (i == -1) {
                    fileInputStream.close();
                    return hex(messageDigest.digest());
                }
                messageDigest.update(bArr, 0, i);
            }
        } catch (Throwable th) {
            try {
                fileInputStream.close();
            } catch (Throwable th2) {
                th.addSuppressed(th2);
            }
            throw th;
        }
    }

    public static String hex(byte[] bArr) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bArr) {
            sb.append(String.format(Locale.ROOT, "%02x", Integer.valueOf(b & 255)));
        }
        return sb.toString();
    }
}
