package io.github.xyz1001.pdsync.android;

import android.content.Context;
import java.io.IOException;

/* loaded from: classes.dex */
public final class SecureConnectionStore {
    private final WebDavConnectionFile file;

    public SecureConnectionStore(Context context) {
        this.file = new WebDavConnectionFile(context.getNoBackupFilesDir());
    }

    public static final class Connection extends WebDavConnectionFile.Value {
        @Override // io.github.xyz1001.pdsync.android.WebDavConnectionFile.Value
        public /* bridge */ /* synthetic */ String toString() {
            return super.toString();
        }

        @Override // io.github.xyz1001.pdsync.android.WebDavConnectionFile.Value
        public /* bridge */ /* synthetic */ void validate() throws IOException {
            super.validate();
        }

        public Connection(String str, String str2, String str3, String str4) {
            super(str, str2, str3, str4);
        }

        public Connection(String endpoint, String username, String password, String profile, String provider) {
            super(endpoint, username, password, profile, provider);
        }
    }

    public boolean exists() {
        return this.file.exists();
    }

    public void save(Connection connection) throws IOException {
        this.file.save(connection);
    }

    public Connection load() throws Exception {
        WebDavConnectionFile.Value value = this.file.load();
        if (value == null) {
            return null;
        }
        return new Connection(value.endpoint, value.username, value.password,
                value.profile, value.provider);
    }

    public void forget() throws IOException {
        this.file.forget();
    }
}
