package app.yomoku;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.ConcurrentHashMap;

/** Writable test document provider for picker results, running in the test APK. */
public class BackupFixtureProvider extends ContentProvider {
    private final ConcurrentHashMap<String, Integer> documentDeleteAttempts = new ConcurrentHashMap<>();

    @Override
    public boolean onCreate() { return true; }

    @Override
    public String getType(Uri uri) { return "application/octet-stream"; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("Backup file accessed on main thread");
        }
        if (mode.contains("w") && uri.getPathSegments().contains("fail-write")) {
            throw new FileNotFoundException("Cannot write to the destination");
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
    @SuppressWarnings("deprecation")
    public Bundle call(String method, String arg, Bundle extras) {
        if ("android:deleteDocument".equals(method)) {
            Uri uri = Build.VERSION.SDK_INT >= 33
                    ? extras.getParcelable("uri", Uri.class) : extras.getParcelable("uri");
            File document = file(uri);
            documentDeleteAttempts.merge(document.getName(), 1, Integer::sum);
            if (!document.delete()) {
                throw new UnsupportedOperationException("Document cannot be deleted");
            }
            return Bundle.EMPTY;
        }
        if ("deleteAttempts".equals(method)) {
            Bundle result = new Bundle();
            result.putInt("count", documentDeleteAttempts.getOrDefault(arg, 0));
            return result;
        }
        return super.call(method, arg, extras);
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) { return file(uri).delete() ? 1 : 0; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        MatrixCursor cursor = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME});
        cursor.addRow(new Object[] {file(uri).getName() + ".yomoku-backup"});
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
