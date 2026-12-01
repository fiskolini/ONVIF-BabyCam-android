package com.babycam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal RTSP client: RTP over TCP (interleaved), Basic/Digest auth,
 * optional ONVIF audio backchannel (Require: www.onvif.org/ver20/backchannel).
 */
public class RtspClient {

    public static final String BACKCHANNEL = "www.onvif.org/ver20/backchannel";

    public interface PacketListener {
        /** Called for every RTP packet received on an interleaved channel. */
        void onRtp(int channel, byte[] buf, int off, int len);
    }

    public static class Response {
        public int status;
        public String reason = "";
        public Map<String, String> headers = new HashMap<String, String>();
        public String body = "";

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }
    }

    private final String host;
    private final int port;
    private final String cleanUrl;
    private String user;
    private String pass;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int cseq = 0;
    private String session;
    private int sessionTimeout = 60;
    private String baseUrl;

    // auth state
    private String authRealm, authNonce, authOpaque, authQop;
    private boolean authBasic;
    private int nc = 0;

    private volatile boolean closed;

    public RtspClient(String url, String user, String pass) {
        // rtsp://[user[:pass]@]host[:port]/path
        Matcher m = Pattern.compile("^rtsp://(?:([^:@/]*)(?::([^@/]*))?@)?([^:/]+)(?::(\\d+))?(/.*)?$",
                Pattern.CASE_INSENSITIVE).matcher(url.trim());
        if (!m.matches()) throw new IllegalArgumentException("Invalid RTSP URL: " + url);
        String u = m.group(1), p = m.group(2);
        this.host = m.group(3);
        this.port = m.group(4) != null ? Integer.parseInt(m.group(4)) : 554;
        String path = m.group(5) != null ? m.group(5) : "/";
        this.cleanUrl = "rtsp://" + host + ":" + port + path;
        this.user = (user != null && user.length() > 0) ? user : dec(u);
        this.pass = (pass != null && pass.length() > 0) ? pass : dec(p);
        this.baseUrl = cleanUrl;
    }

    private static String dec(String s) {
        if (s == null) return null;
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    public String getHost() { return host; }

    public int getSessionTimeout() { return sessionTimeout; }

    public void connect(int timeoutMs) throws IOException {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.connect(new InetSocketAddress(host, port), timeoutMs);
        socket.setSoTimeout(timeoutMs);
        in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        out = socket.getOutputStream();
    }

    public void setReadTimeout(int ms) throws IOException {
        if (socket != null) socket.setSoTimeout(ms);
    }

    /* ---------------- requests ---------------- */

    public Response options() throws IOException {
        return request("OPTIONS", cleanUrl, null, null);
    }

    public Sdp describe(boolean backchannel) throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Accept", "application/sdp");
        if (backchannel) h.put("Require", BACKCHANNEL);
        Response r = request("DESCRIBE", cleanUrl, h, null);
        if (r.status != 200) throw new RtspException("DESCRIBE failed: " + r.status + " " + r.reason, r.status);
        String cb = r.header("Content-Base");
        if (cb == null) cb = r.header("Content-Location");
        if (cb != null) baseUrl = cb.trim();
        return Sdp.parse(r.body);
    }

    public void setup(Sdp sdp, Sdp.Media media, int channel, boolean backchannel) throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Transport", "RTP/AVP/TCP;unicast;interleaved=" + channel + "-" + (channel + 1));
        if (backchannel) h.put("Require", BACKCHANNEL);
        String uri = controlUrl(sdp.sessionControl, media.control);
        Response r = request("SETUP", uri, h, null);
        if (r.status != 200) throw new RtspException("SETUP failed: " + r.status + " " + r.reason, r.status);
        String s = r.header("Session");
        if (s != null) {
            String[] parts = s.split(";");
            session = parts[0].trim();
            for (String p : parts) {
                p = p.trim();
                if (p.toLowerCase(Locale.US).startsWith("timeout=")) {
                    try { sessionTimeout = Integer.parseInt(p.substring(8).trim()); } catch (Exception ignored) {}
                }
            }
        }
        media.channel = channel;
    }

    public void play(boolean backchannel) throws IOException {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Range", "npt=0.000-");
        if (backchannel) h.put("Require", BACKCHANNEL);
        Response r = request("PLAY", baseUrlForPlay(), h, null);
        if (r.status != 200) throw new RtspException("PLAY failed: " + r.status + " " + r.reason, r.status);
    }

    /** Keep-alive sent while streaming; response is consumed by the read loop. */
    public void sendKeepAlive() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("GET_PARAMETER ").append(baseUrlForPlay()).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(++cseq).append("\r\n");
        appendAuth(sb, "GET_PARAMETER", baseUrlForPlay());
        if (session != null) sb.append("Session: ").append(session).append("\r\n");
        sb.append("User-Agent: BabyCam\r\n\r\n");
        writeRaw(sb.toString().getBytes("UTF-8"));
    }

    public void teardown() {
        try {
            if (out != null && session != null) {
                StringBuilder sb = new StringBuilder();
                sb.append("TEARDOWN ").append(baseUrlForPlay()).append(" RTSP/1.0\r\n");
                sb.append("CSeq: ").append(++cseq).append("\r\n");
                appendAuth(sb, "TEARDOWN", baseUrlForPlay());
                sb.append("Session: ").append(session).append("\r\n\r\n");
                writeRaw(sb.toString().getBytes("UTF-8"));
            }
        } catch (Exception ignored) {
        }
    }

    public void close() {
        closed = true;
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
    }

    public boolean isClosed() { return closed; }

    private String baseUrlForPlay() {
        return baseUrl != null ? baseUrl : cleanUrl;
    }

    private String controlUrl(String sessionControl, String control) {
        String base = baseUrlForPlay();
        if (sessionControl != null && sessionControl.startsWith("rtsp://")) base = sessionControl;
        if (control == null || control.equals("*")) return base;
        if (control.toLowerCase(Locale.US).startsWith("rtsp://")) return control;
        if (base.endsWith("/")) return base + control;
        return base + "/" + control;
    }

    private Response request(String method, String uri, Map<String, String> headers, byte[] body) throws IOException {
        Response r = sendAndRead(method, uri, headers, body);
        if (r.status == 401 && user != null) {
            String wa = r.header("WWW-Authenticate");
            if (wa != null) {
                parseChallenge(wa);
                r = sendAndRead(method, uri, headers, body);
            }
        }
        return r;
    }

    private Response sendAndRead(String method, String uri, Map<String, String> headers, byte[] body) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n");
        sb.append("CSeq: ").append(++cseq).append("\r\n");
        sb.append("User-Agent: BabyCam\r\n");
        appendAuth(sb, method, uri);
        if (session != null) sb.append("Session: ").append(session).append("\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        if (body != null) sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("\r\n");
        writeRaw(sb.toString().getBytes("UTF-8"));
        if (body != null) writeRaw(body);
        // Read until we get an RTSP response (skip any interleaved data)
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("Connection closed");
            if (b == '$') {
                skipInterleaved();
                continue;
            }
            return readResponse(b);
        }
    }

    private void skipInterleaved() throws IOException {
        readByte();
        int len = (readByte() << 8) | readByte();
        long left = len;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) { readByte(); s = 1; }
            left -= s;
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("Connection closed");
        return b;
    }

    private String readLine(int firstByte) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(128);
        int b = firstByte;
        if (b < 0) b = readByte();
        while (true) {
            if (b == '\n') break;
            if (b != '\r') bo.write(b);
            if (bo.size() > 8192) throw new IOException("Header line too long");
            b = readByte();
        }
        return bo.toString("UTF-8");
    }

    private Response readResponse(int firstByte) throws IOException {
        Response r = new Response();
        String status = readLine(firstByte);
        // RTSP/1.0 200 OK
        String[] parts = status.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("RTSP")) throw new IOException("Bad RTSP response: " + status);
        r.status = Integer.parseInt(parts[1].trim());
        if (parts.length > 2) r.reason = parts[2];
        String line;
        while ((line = readLine(-1)).length() > 0) {
            int i = line.indexOf(':');
            if (i > 0) {
                String k = line.substring(0, i).trim().toLowerCase(Locale.US);
                String v = line.substring(i + 1).trim();
                // keep first WWW-Authenticate that is Digest if multiple
                if (k.equals("www-authenticate") && r.headers.containsKey(k)
                        && r.headers.get(k).toLowerCase(Locale.US).startsWith("digest")) continue;
                r.headers.put(k, v);
            }
        }
        String cl = r.header("Content-Length");
        if (cl != null) {
            int n = Integer.parseInt(cl.trim());
            byte[] buf = new byte[n];
            int off = 0;
            while (off < n) {
                int k = in.read(buf, off, n - off);
                if (k < 0) throw new EOFException();
                off += k;
            }
            r.body = new String(buf, "UTF-8");
        }
        return r;
    }

    /* ---------------- streaming loop ---------------- */

    /** Blocking read loop. Returns only via exception (or when closed). */
    public void readLoop(PacketListener listener) throws IOException {
        byte[] buf = new byte[65536 + 4];
        while (!closed) {
            int b = in.read();
            if (b < 0) throw new EOFException("Stream closed by camera");
            if (b == '$') {
                int ch = readByte();
                int len = (readByte() << 8) | readByte();
                int off = 0;
                while (off < len) {
                    int k = in.read(buf, off, len - off);
                    if (k < 0) throw new EOFException();
                    off += k;
                }
                listener.onRtp(ch, buf, 0, len);
            } else if (b == 'R') {
                // response to keepalive (e.g. "RTSP/1.0 200 OK")
                readResponse(b);
            }
            // else: garbage byte, skip and resync
        }
    }

    /** Send one interleaved RTP packet (used for backchannel). */
    public void sendInterleaved(int channel, byte[] rtp, int len) throws IOException {
        byte[] hdr = new byte[]{'$', (byte) channel, (byte) (len >> 8), (byte) len};
        synchronized (this) {
            out.write(hdr);
            out.write(rtp, 0, len);
            out.flush();
        }
    }

    private void writeRaw(byte[] data) throws IOException {
        synchronized (this) {
            out.write(data);
            out.flush();
        }
    }

    /* ---------------- auth ---------------- */

    private void parseChallenge(String wa) {
        if (wa.toLowerCase(Locale.US).startsWith("basic")) {
            authBasic = true;
            return;
        }
        authBasic = false;
        authRealm = param(wa, "realm");
        authNonce = param(wa, "nonce");
        authOpaque = param(wa, "opaque");
        String qop = param(wa, "qop");
        authQop = (qop != null && qop.contains("auth")) ? "auth" : null;
        nc = 0;
    }

    private static String param(String h, String name) {
        Matcher m = Pattern.compile(name + "=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE).matcher(h);
        if (m.find()) return m.group(1);
        m = Pattern.compile(name + "=([^,\\s]*)", Pattern.CASE_INSENSITIVE).matcher(h);
        if (m.find()) return m.group(1);
        return null;
    }

    private void appendAuth(StringBuilder sb, String method, String uri) {
        if (user == null) return;
        String pw = pass != null ? pass : "";
        if (authBasic) {
            String cred = android.util.Base64.encodeToString((user + ":" + pw).getBytes(), android.util.Base64.NO_WRAP);
            sb.append("Authorization: Basic ").append(cred).append("\r\n");
        } else if (authNonce != null) {
            String ha1 = md5(user + ":" + authRealm + ":" + pw);
            String ha2 = md5(method + ":" + uri);
            String resp;
            String extra = "";
            if (authQop != null) {
                nc++;
                String ncs = String.format(Locale.US, "%08x", nc);
                String cnonce = Long.toHexString(Double.doubleToLongBits(Math.random()));
                resp = md5(ha1 + ":" + authNonce + ":" + ncs + ":" + cnonce + ":" + authQop + ":" + ha2);
                extra = ", qop=" + authQop + ", nc=" + ncs + ", cnonce=\"" + cnonce + "\"";
            } else {
                resp = md5(ha1 + ":" + authNonce + ":" + ha2);
            }
            sb.append("Authorization: Digest username=\"").append(user)
                    .append("\", realm=\"").append(authRealm)
                    .append("\", nonce=\"").append(authNonce)
                    .append("\", uri=\"").append(uri)
                    .append("\", response=\"").append(resp).append('"');
            if (authOpaque != null) sb.append(", opaque=\"").append(authOpaque).append('"');
            sb.append(extra).append("\r\n");
        }
    }

    static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static class RtspException extends IOException {
        public final int status;

        public RtspException(String msg, int status) {
            super(msg);
            this.status = status;
        }
    }

    /* ---------------- SDP ---------------- */

    public static class Sdp {
        public String sessionControl;
        public String sessionDirection;
        public List<Media> media = new ArrayList<Media>();

        public static class Media {
            public String type;          // video / audio
            public int payloadType = -1;
            public String codec = "";    // H264, PCMU, PCMA, MPEG4-GENERIC, L16...
            public int clockRate = 90000;
            public int channels = 1;
            public Map<String, String> fmtp = new HashMap<String, String>();
            public String control;
            public String direction;     // sendonly / recvonly / sendrecv / null
            public int channel = -1;     // interleaved channel after SETUP

            /** From the camera's perspective: sendonly means camera RECEIVES (backchannel). */
            public boolean isBackchannel() {
                return "sendonly".equals(direction);
            }
        }

        public static Sdp parse(String text) {
            Sdp sdp = new Sdp();
            Media cur = null;
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (line.length() < 2 || line.charAt(1) != '=') continue;
                char t = line.charAt(0);
                String v = line.substring(2);
                if (t == 'm') {
                    cur = new Media();
                    String[] p = v.split(" ");
                    cur.type = p[0];
                    if (p.length > 3) {
                        try { cur.payloadType = Integer.parseInt(p[3]); } catch (Exception ignored) {}
                    }
                    // static payload types
                    if (cur.payloadType == 0) { cur.codec = "PCMU"; cur.clockRate = 8000; }
                    if (cur.payloadType == 8) { cur.codec = "PCMA"; cur.clockRate = 8000; }
                    sdp.media.add(cur);
                } else if (t == 'a') {
                    String key = v, val = "";
                    int i = v.indexOf(':');
                    if (i > 0) { key = v.substring(0, i); val = v.substring(i + 1); }
                    if (key.equals("control")) {
                        if (cur == null) sdp.sessionControl = val; else cur.control = val;
                    } else if (key.equals("sendonly") || key.equals("recvonly") || key.equals("sendrecv") || key.equals("inactive")) {
                        if (cur == null) sdp.sessionDirection = key; else cur.direction = key;
                    } else if (key.equals("rtpmap") && cur != null) {
                        // 96 H264/90000  or 97 MPEG4-GENERIC/16000/1
                        String[] p = val.split(" ", 2);
                        if (p.length == 2) {
                            String[] c = p[1].split("/");
                            cur.codec = c[0].toUpperCase(Locale.US);
                            if (c.length > 1) try { cur.clockRate = Integer.parseInt(c[1].trim()); } catch (Exception ignored) {}
                            if (c.length > 2) try { cur.channels = Integer.parseInt(c[2].trim()); } catch (Exception ignored) {}
                        }
                    } else if (key.equals("fmtp") && cur != null) {
                        String[] p = val.split(" ", 2);
                        if (p.length == 2) {
                            for (String kv : p[1].split(";")) {
                                int j = kv.indexOf('=');
                                if (j > 0) cur.fmtp.put(kv.substring(0, j).trim().toLowerCase(Locale.US), kv.substring(j + 1).trim());
                            }
                        }
                    }
                }
            }
            for (Media m : sdp.media) {
                if (m.direction == null) m.direction = sdp.sessionDirection;
            }
            return sdp;
        }
    }
}
