package zone.best.constelacao;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/** Expõe, por URI temporária concedida, somente dois lugares do app:
 *  - PNGs gerados (filesDir/imagens), leitura, para compartilhar;
 *  - a foto do anexo "Câmera" do chat (filesDir/camera/*.jpg),
 *    escrita pelo app de câmera do aparelho e leitura de volta pelo
 *    WebView como anexo. Nenhum outro caminho é alcançável. */
public class ImageProvider extends ContentProvider {
    private File resolve(Uri uri) throws FileNotFoundException {
        java.util.List<String> seg = uri.getPathSegments();
        String dirName;
        String name;
        String ext;
        if (seg.size() == 2 && "camera".equals(seg.get(0))) {
            dirName = "camera"; name = seg.get(1); ext = ".jpg";
        } else if (seg.size() == 1) {
            dirName = "imagens"; name = seg.get(0); ext = ".png";
        } else {
            throw new FileNotFoundException("arquivo inválido");
        }
        if (name == null || name.contains("/") || name.contains("\\")
                || !name.endsWith(ext))
            throw new FileNotFoundException("arquivo inválido");
        File dir = new File(getContext().getFilesDir(), dirName);
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator))
                throw new FileNotFoundException("arquivo inválido");
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("arquivo inválido");
        }
        return f;
    }

    private boolean isCamera(Uri uri) {
        java.util.List<String> seg = uri.getPathSegments();
        return seg.size() == 2 && "camera".equals(seg.get(0));
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File f = resolve(uri);
        if (isCamera(uri)) {
            // O app de câmera escreve ("w"/"wt"/"rw"); o WebView lê.
            if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode));
        }
        if (!"r".equals(mode)) throw new FileNotFoundException("somente leitura");
        if (!f.isFile()) throw new FileNotFoundException("imagem não encontrada");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        try {
            File f = resolve(uri);
            c.addRow(new Object[]{f.getName(), f.isFile() ? f.length() : 0L});
        } catch (FileNotFoundException ignored) {}
        return c;
    }

    @Override public String getType(Uri uri) {
        return isCamera(uri) ? "image/jpeg" : "image/png";
    }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
