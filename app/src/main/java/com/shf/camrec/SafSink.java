package com.shf.camrec;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Writes clips onto the USB stick through SAF.
 *
 * vold mounts the stick at /mnt/media_rw/Udisk with uid=gid=1023(media_rw) and
 * fmask=0007, and publishes no /storage/<uuid> alias, so any third-party UID
 * (or adb shell) gets EACCES on a plain path. ACTION_OPEN_DOCUMENT_TREE is the
 * only clean route: the user grants one folder, we keep a persistable URI
 * permission, and ExternalStorageProvider — which does carry gid 1023 — writes
 * on our behalf afterwards, with no prompt and no special permission.
 */
public final class SafSink {

    private static final String PREF = "camrec";
    private static final String KEY_TREE = "tree_uri";
    private static final String KEY_NAME = "tree_name";

    private SafSink() {
    }

    public static Uri treeUri(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String s = sp.getString(KEY_TREE, null);
        return s == null ? null : Uri.parse(s);
    }

    public static String treeName(Context c) {
        return c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getString(KEY_NAME, null);
    }

    public static void clear(Context c) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply();
    }

    public static void save(Context c, Intent data) {
        Uri uri = data.getData();
        if (uri == null) return;
        try {
            c.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignore) {
        }
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_TREE, uri.toString())
                .putString(KEY_NAME, displayName(c, uri))
                .apply();
    }

    public static String displayName(Context c, Uri treeUri) {
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri));
            try (Cursor cur = c.getContentResolver().query(doc,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null)) {
                if (cur != null && cur.moveToFirst()) return cur.getString(0);
            }
        } catch (Throwable ignore) {
        }
        return treeUri.getLastPathSegment();
    }

    private static Uri treeDoc(Context c) {
        Uri tree = treeUri(c);
        if (tree == null) return null;
        return DocumentsContract.buildDocumentUriUsingTree(tree,
                DocumentsContract.getTreeDocumentId(tree));
    }

    public static Uri createFile(Context c, String name, String mime) throws Exception {
        Uri parent = treeDoc(c);
        if (parent == null) throw new Exception("还没有选择 U 盘目录");
        Uri created = DocumentsContract.createDocument(c.getContentResolver(),
                parent, mime, name);
        if (created == null) throw new Exception("createDocument 返回 null（目录不可写？）");
        return created;
    }

    /** Streams a local file into a freshly created document. Returns bytes written. */
    public static long copyTo(Context c, File src, String name, String mime,
                              Recorder.Log log) throws Exception {
        Uri dst = createFile(c, name, mime);
        long total = 0;
        InputStream in = new FileInputStream(src);
        OutputStream out = c.getContentResolver().openOutputStream(dst, "w");
        if (out == null) throw new Exception("openOutputStream 返回 null");
        try {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
        } finally {
            try { out.close(); } catch (Throwable ignore) {}
            try { in.close(); } catch (Throwable ignore) {}
        }
        long remote = sizeOf(c, dst);
        if (remote != total) {
            throw new Exception("远端校验不一致 " + remote + " != " + total);
        }
        return total;
    }

    public static long sizeOf(Context c, Uri doc) {
        try (Cursor cur = c.getContentResolver().query(doc,
                new String[]{DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getLong(0);
        } catch (Throwable ignore) {
        }
        return -1;
    }

    public static final class Item {
        public final String name;
        public final Uri uri;
        public final long size;
        public final long modified;

        Item(String name, Uri uri, long size, long modified) {
            this.name = name;
            this.uri = uri;
            this.size = size;
            this.modified = modified;
        }
    }

    /** All *.mp4 currently sitting in the granted folder, oldest name first. */
    public static List<Item> listClips(Context c) {
        List<Item> out = new ArrayList<>();
        Uri parent = treeDoc(c);
        if (parent == null) return out;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri(c), DocumentsContract.getTreeDocumentId(treeUri(c)));
        String[] proj = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor cur = c.getContentResolver().query(children, proj, null, null, null)) {
            while (cur != null && cur.moveToNext()) {
                String name = cur.getString(1);
                if (name == null || !name.startsWith(RecService.CLIP_PREFIX)) continue;
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri(c), cur.getString(0));
                out.add(new Item(name, doc, cur.getLong(2), cur.getLong(3)));
            }
        } catch (Throwable ignore) {
        }
        Collections.sort(out, (a, b) -> a.name.compareTo(b.name));
        return out;
    }

    /**
     * Hands a clip to whatever player the user has installed.
     *
     * The read grant we hold is on the *tree*, and child documents inherit it,
     * so we relay it to the player with FLAG_GRANT_READ_URI_PERMISSION. Without
     * that flag the player gets a SecurityException on openFd and shows a black
     * screen — which is exactly the failure people mis-read as "the file is
     * broken".
     */
    public static Intent playIntent(Uri doc) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(doc, "video/mp4");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return i;
    }

    public static boolean delete(Context c, Uri doc) {
        try {
            return DocumentsContract.deleteDocument(c.getContentResolver(), doc);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Copies a document out of the granted folder into a local file. */
    public static long importTo(Context c, Uri doc, File dst) throws Exception {
        InputStream in = c.getContentResolver().openInputStream(doc);
        if (in == null) throw new Exception("openInputStream 返回 null");
        OutputStream out = new java.io.FileOutputStream(dst);
        long total = 0;
        try {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
        } finally {
            try { out.close(); } catch (Throwable ignore) {}
            try { in.close(); } catch (Throwable ignore) {}
        }
        return total;
    }

    /**
     * Keeps only the newest {@code keep} clips, deleting the oldest ones.
     * Names are timestamp based, so plain lexicographic order is time order.
     *
     * 1.4.0: clips whose name starts with {@link RecService#EVENT_PREFIX} are
     * PROTECTED — they are the "someone came close" evidence the user asked to
     * keep until he deletes them by hand. They never take part in the rolling
     * overwrite, and they are not counted against {@code keep} either.
     */
    public static int prune(Context c, int keep, Recorder.Log log) {
        List<Item> all = new ArrayList<>();
        int protectedCount = 0;
        for (Item it : listClips(c)) {
            if (it.name.startsWith(RecService.EVENT_PREFIX)) {
                protectedCount++;
                continue;
            }
            all.add(it);
        }
        int removed = 0;
        while (all.size() > keep) {
            Item oldest = all.remove(0);
            if (delete(c, oldest.uri)) {
                removed++;
                log.say("循环覆盖：删除最旧 " + oldest.name);
            } else {
                log.say("删除失败 " + oldest.name);
                break;
            }
        }
        if (protectedCount > 0 && removed > 0) {
            log.say("（另有 " + protectedCount + " 个事件片段受保护，未参与覆盖）");
        }
        return removed;
    }

    /** Total bytes of every *.mp4 with the given name prefix (event quota display). */
    public static long bytesOf(Context c, String prefix) {
        long total = 0;
        for (Item it : listClips(c)) {
            if (it.name.startsWith(prefix)) total += Math.max(0, it.size);
        }
        return total;
    }

    /** Count of clips with the given prefix. */
    public static int countOf(Context c, String prefix) {
        int n = 0;
        for (Item it : listClips(c)) {
            if (it.name.startsWith(prefix)) n++;
        }
        return n;
    }
}
