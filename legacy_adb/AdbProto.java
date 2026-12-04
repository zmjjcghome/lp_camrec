package com.shf.camrec;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.PrivateKey;
import java.security.Signature;

/**
 * Minimal ADB wire protocol over TCP: CNXN / AUTH / OPEN / WRTE / OKAY / CLSE.
 *
 * Pure Java, NO Android classes - the identical file is compiled by the APK
 * and by the desktop verification tool (tools/com/shf/floatdesk/AdbCli.java).
 *
 * Purpose: run window-management "am" commands with the shell identity so a
 * normal third-party app can remove stale tasks and resize freeform windows.
 * This class never writes settings, never touches /system, /vendor, /data,
 * never calls pm grant / appops / wm. It ONLY opens a shell channel.
 */
public final class AdbProto {

    public interface Logger {
        void log(String s);
    }

    private static final int A_SYNC = 0x434e5953;
    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int A_VERSION = 0x01000000;
    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private final String host;
    private final int port;
    private final PrivateKey key;
    private final String pubkey;   // adb "QAAAA...= user@host" line, may be null
    private final Logger log;

    private Socket sock;
    private InputStream is;
    private OutputStream os;
    private int localId = 1;
    private int maxPayload = 4096;

    public AdbProto(String host, int port, PrivateKey key, String pubkey, Logger log) {
        this.host = host;
        this.port = port;
        this.key = key;
        this.pubkey = pubkey;
        this.log = log;
    }

    /** CNXN handshake, including RSA token signature if adbd asks for it. */
    public synchronized void connect() throws Exception {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 3000);
        sock.setSoTimeout(8000);   // may wait for the one-time ADB authorization dialog
        is = sock.getInputStream();
        os = sock.getOutputStream();

        send(A_CNXN, A_VERSION, maxPayload, cstr("host::"));
        int authRounds = 0;
        for (int i = 0; i < 10; i++) {
            Pkt p = recv();
            if (p.cmd == A_CNXN) {
                maxPayload = Math.min(p.arg1 > 0 ? p.arg1 : 4096, 262144);
                // restore a short timeout for normal commands
                sock.setSoTimeout(6000);
                log.log("CNXN ok, maxPayload=" + maxPayload + ", authRounds=" + authRounds);
                return;
            }
            if (p.cmd == A_AUTH && p.arg0 == AUTH_TOKEN) {
                authRounds++;
                log.log("AUTH_TOKEN #" + authRounds + " len=" + p.data.length);
                if (authRounds == 1 && key != null) {
                    send(A_AUTH, AUTH_SIGNATURE, 0, sign(p.data));
                } else if (pubkey != null && authRounds <= 2) {
                    // adbd did not trust the signature -> send our public key,
                    // which triggers the one-time "Allow USB debugging?" prompt.
                    log.log("sending AUTH_RSAPUBLICKEY (" + pubkey.length() + " chars)");
                    send(A_AUTH, AUTH_RSAPUBLICKEY, 0, cstr(pubkey));
                } else {
                    throw new IOException("ADB authorization not granted (no trusted key / no dialog)");
                }
                continue;
            }
            log.log("handshake: unexpected packet 0x" + Integer.toHexString(p.cmd)
                    + " arg0=" + p.arg0 + " len=" + p.data.length);
        }
        throw new IOException("ADB handshake did not complete");
    }

    /**
     * Execute one shell command and return its stdout.
     *
     * Protocol fix (v0.2.2, kept in v0.2.5): the old loop broke on ANY A_CLSE,
     * including a stale CLSE left over from the previous stream (we never
     * replied with our own CLSE). That
     * made every other command return an empty string, so "am stack list" was
     * parsed as "no stacks", stale tasks were never removed and both windows
     * were matched to the wrong taskIds. Now we append a unique marker, filter
     * packets by our local id, and close the stream properly.
     */
    public synchronized String shell(String cmd) throws Exception {
        if (sock == null || sock.isClosed()) throw new IOException("not connected");
        final int lid = ++localId;
        final String marker = "__FDEND_" + lid + "_" + System.nanoTime() + "__";
        send(A_OPEN, lid, 0, cstr("shell:" + cmd + " ; echo " + marker));

        StringBuilder sb = new StringBuilder();
        int remote = -1;
        boolean gotMarker = false;
        for (int i = 0; i < 8000; i++) {
            Pkt p = recv();
            if (p.cmd == A_WRTE) {
                // WRTE.arg0 = peer local id, WRTE.arg1 = our local id
                send(A_OKAY, p.arg1, p.arg0);
                if (p.arg1 == lid) {
                    remote = p.arg0;
                    sb.append(new String(p.data, "UTF-8"));
                    if (sb.indexOf(marker) >= 0) {
                        gotMarker = true;
                        break;
                    }
                }
            } else if (p.cmd == A_CLSE) {
                // Only our own stream's close ends the command; ignore stale ones.
                if (p.arg1 == lid) break;
            } else if (p.cmd == A_OKAY || p.cmd == A_SYNC) {
                // OPEN acknowledgement
            }
        }
        try {
            send(A_CLSE, lid, remote > 0 ? remote : 0);
        } catch (Throwable ignore) {
        }
        int k = sb.indexOf(marker);
        String out = (k >= 0 ? sb.substring(0, k) : sb.toString()).replace("\r", "");
        if (!gotMarker && log != null) {
            log.log("marker missing for [" + cmd + "], got " + out.length() + " chars");
        }
        return out;
    }

    public synchronized void close() {
        try {
            if (sock != null) sock.close();
        } catch (Throwable ignore) {
        }
        sock = null;
    }

    // ---------------- wire ----------------

    private static final class Pkt {
        final int cmd, arg0, arg1;
        final byte[] data;

        Pkt(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    private void send(int cmd, int arg0, int arg1) throws IOException {
        send(cmd, arg0, arg1, new byte[0]);
    }

    private void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int sum = 0;
        for (int i = 0; i < len; i++) sum += (data[i] & 0xff);
        ByteBuffer b = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd);
        b.putInt(arg0);
        b.putInt(arg1);
        b.putInt(len);
        b.putInt(sum);
        b.putInt(cmd ^ 0xffffffff);
        if (len > 0) b.put(data);
        os.write(b.array());
        os.flush();
    }

    private Pkt recv() throws IOException {
        byte[] h = readFully(24);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = b.getInt();
        int arg0 = b.getInt();
        int arg1 = b.getInt();
        int len = b.getInt();
        /* data_check */ b.getInt();
        /* magic      */ b.getInt();
        if (len < 0 || len > 1024 * 1024) throw new IOException("bad packet length " + len);
        return new Pkt(cmd, arg0, arg1, readFully(len));
    }

    private byte[] readFully(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = is.read(buf, off, n - off);
            if (r < 0) throw new IOException("connection closed (wanted " + n + " bytes)");
            off += r;
        }
        return buf;
    }

    private byte[] sign(byte[] token) throws Exception {
        Signature s = Signature.getInstance("SHA1withRSA");
        s.initSign(key);
        s.update(token);
        return s.sign();
    }

    private static byte[] cstr(String s) {
        byte[] raw = s.getBytes(java.nio.charset.Charset.forName("UTF-8"));
        byte[] out = new byte[raw.length + 1];
        System.arraycopy(raw, 0, out, 0, raw.length);
        return out;
    }
}
