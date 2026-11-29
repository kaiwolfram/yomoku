package app.yomoku;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/** Writable test document provider for picker results, running in the test APK. */
public class BackupFixtureProvider extends ContentProvider {
    @Override
    public boolean onCreate() { return true; }

    @Override
    public String getType(Uri uri) { return "application/octet-stream"; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("Backup file accessed on main thread");
        }
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode));
    }

    private File file(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("backup-[0-9]+")) {
            throw new IllegalArgumentException("Invalid fixture name");
        }
        return new File(getContext().getCacheDir(), name);
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) { return file(uri).delete() ? 1 : 0; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
