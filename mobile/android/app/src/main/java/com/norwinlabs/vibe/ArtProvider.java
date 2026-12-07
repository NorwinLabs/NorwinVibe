package com.norwinlabs.vibe;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;

/**
 * Album covers for the Android Auto browse tree: content://<package>.art/s/<songId> is the cover in that song's tags (or a
 * cover.jpg / folder.jpg next to it), scaled down and cached. Not exported: AutoBrowserService grants the car read access.
 */
public class ArtProvider extends ContentProvider {
    private static final int SIZE = 480; // big enough for the car's large tiles, small enough to load quickly

    static Uri base(Context c) { return Uri.parse("content://" + c.getPackageName() + ".art/"); }
    static Uri uri(Context c, String songId) { return Uri.parse("content://" + c.getPackageName() + ".art/s/" + Uri.encode(songId)); }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) { return "image/jpeg"; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context c = getContext();
        java.util.List<String> seg = uri.getPathSegments();
        if (c == null || seg.size() != 2 || !"s".equals(seg.get(0))) throw new FileNotFoundException();
        String id = seg.get(1);
        File dir = new File(c.getCacheDir(), "art");
        if (!dir.exists()) dir.mkdirs();
        String name = Integer.toHexString(id.hashCode()) + "_" + id.length();
        File out = new File(dir, name + ".jpg"), none = new File(dir, name + ".none");
        if (!out.exists()) {
            if (none.exists() && System.currentTimeMillis() - none.lastModified() < 24 * 3600 * 1000L) throw new FileNotFoundException(); // looked yesterday: no cover
            AutoBrowserService.Song s = AutoBrowserService.song(c, id);
            Bitmap bmp = s == null || s.path.isEmpty() ? null : read(s.path);
            if (bmp == null) { try { none.createNewFile(); none.setLastModified(System.currentTimeMillis()); } catch (Exception ignored) { } throw new FileNotFoundException(); }
            File tmp = new File(dir, name + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { bmp.compress(Bitmap.CompressFormat.JPEG, 85, o); } catch (Exception e) { throw new FileNotFoundException(); }
            if (!tmp.renameTo(out)) throw new FileNotFoundException();
        }
        return ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private static Bitmap read(String path) {
        byte[] raw = null;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try { r.setDataSource(path); raw = r.getEmbeddedPicture(); } catch (Exception ignored) { } finally { try { r.release(); } catch (Exception ignored) { } }
        if (raw != null) { Bitmap b = decode(raw, null); if (b != null) return b; }
        File folder = new File(path).getParentFile(); // no cover in the tags: one saved next to the songs
        if (folder != null) for (String n : new String[]{ "cover.jpg", "folder.jpg", "Cover.jpg", "Folder.jpg", "cover.png", "album.jpg", "AlbumArt.jpg" }) {
            File f = new File(folder, n);
            if (f.isFile()) { Bitmap b = decode(null, f.getPath()); if (b != null) return b; }
        }
        return null;
    }

    private static Bitmap decode(byte[] raw, String file) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
            if (raw != null) BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds); else BitmapFactory.decodeFile(file, bounds);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = Math.max(1, Math.max(bounds.outWidth, bounds.outHeight) / SIZE);
            Bitmap b = raw != null ? BitmapFactory.decodeByteArray(raw, 0, raw.length, o) : BitmapFactory.decodeFile(file, o);
            if (b == null) return null;
            int w = b.getWidth(), h = b.getHeight(), big = Math.max(w, h);
            if (big > SIZE) b = Bitmap.createScaledBitmap(b, Math.round(w * (float) SIZE / big), Math.round(h * (float) SIZE / big), true);
            return b;
        } catch (Exception | OutOfMemoryError e) { return null; }
    }

    // covers only: nothing to query or change
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
