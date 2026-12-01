package com.babycam;

import android.util.Base64;
import android.util.Log;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Small ONVIF SOAP client: device capabilities, media profiles / stream URI,
 * PTZ (continuous move, stop, presets) and imaging (IR cut filter = day/night).
 * Uses WS-Security UsernameToken digest, with HTTP Digest fallback.
 */
public class Onvif {
    private static final String TAG = "BabyCamOnvif";

    private static final String NS = "xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" "
            + "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\" "
            + "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" "
            + "xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" "
            + "xmlns:timg=\"http://www.onvif.org/ver20/imaging/wsdl\" "
            + "xmlns:tt=\"http://www.onvif.org/ver10/schema\"";

    public static class Preset {
        public String token;
        public String name;

        @Override
        public String toString() {
            return name != null && name.length() > 0 ? name : ("Preset " + token);
        }
    }

    private final String deviceUrl;
    private final String user;
    private final String pass;
    private long clockOffsetMs = 0;
    private boolean initialized;

    public String mediaUrl, ptzUrl, imagingUrl;
    public String profileToken, videoSourceToken;
    public List<String> profileTokens = new ArrayList<String>();

    // HTTP digest state
    private String httpDigestChallenge;

    public Onvif(String host, int port, String user, String pass) {
        this.deviceUrl = "http://" + host + ":" + port + "/onvif/device_service";
        this.user = user;
        this.pass = pass;
    }

    public Onvif(String deviceServiceUrl, String user, String pass, boolean isUrl) {
        this.deviceUrl = deviceServiceUrl;
        this.user = user;
        this.pass = pass;
    }

    public boolean isInitialized() { return initialized; }

    /** Discover services and pick a media profile (0 = main stream, 1 = sub stream). */
    public synchronized void init(int profileIndex) throws IOException {
        // 1. Sync clock (WS-Security digests are time sensitive)
        try {
            Document d = call(deviceUrl, "<tds:GetSystemDateAndTime/>", false);
            Element utc = first(d, "UTCDateTime");
            if (utc != null) {
                Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                c.set(intOf(utc, "Year"), intOf(utc, "Month") - 1, intOf(utc, "Day"),
                        intOf(utc, "Hour"), intOf(utc, "Minute"), intOf(utc, "Second"));
                clockOffsetMs = c.getTimeInMillis() - System.currentTimeMillis();
            }
        } catch (Exception e) {
            Log.w(TAG, "GetSystemDateAndTime failed", e);
        }

        // 2. Capabilities
        Document caps = call(deviceUrl, "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>", true);
        mediaUrl = xaddr(caps, "Media");
        ptzUrl = xaddr(caps, "PTZ");
        imagingUrl = xaddr(caps, "Imaging");
        if (mediaUrl == null) mediaUrl = deviceUrl;
        mediaUrl = fixHost(mediaUrl);
        ptzUrl = fixHost(ptzUrl);
        imagingUrl = fixHost(imagingUrl);

        // 3. Profiles
        Document profs = call(mediaUrl, "<trt:GetProfiles/>", true);
        NodeList pl = profs.getElementsByTagNameNS("*", "Profiles");
        profileTokens.clear();
        List<String> sources = new ArrayList<String>();
        for (int i = 0; i < pl.getLength(); i++) {
            Element p = (Element) pl.item(i);
            profileTokens.add(p.getAttribute("token"));
            Element vsc = firstChild(p, "VideoSourceConfiguration");
            Element st = vsc != null ? firstChild(vsc, "SourceToken") : null;
            sources.add(st != null ? st.getTextContent().trim() : null);
        }
        if (profileTokens.isEmpty()) throw new IOException("Camera returned no media profiles");
        int idx = Math.min(Math.max(0, profileIndex), profileTokens.size() - 1);
        profileToken = profileTokens.get(idx);
        videoSourceToken = sources.get(idx);
        if (videoSourceToken == null) {
            for (String s : sources) if (s != null) { videoSourceToken = s; break; }
        }
        initialized = true;
    }

    /** Device service may report an internal IP/hostname; force the one we connected to. */
    private String fixHost(String url) {
        if (url == null) return null;
        try {
            URL dev = new URL(deviceUrl);
            URL u = new URL(url);
            return new URL(u.getProtocol(), dev.getHost(), u.getPort() == -1 ? dev.getPort() : u.getPort(), u.getFile()).toString();
        } catch (Exception e) {
            return url;
        }
    }

    public String getStreamUri() throws IOException {
        Document d = call(mediaUrl, "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
                + "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>"
                + "<trt:ProfileToken>" + esc(profileToken) + "</trt:ProfileToken></trt:GetStreamUri>", true);
        Element uri = first(d, "Uri");
        if (uri == null) throw new IOException("No stream URI in response");
        return uri.getTextContent().trim();
    }

    /* ---------------- PTZ ---------------- */

    public boolean hasPtz() { return ptzUrl != null; }

    public void continuousMove(float x, float y) throws IOException {
        requirePtz();
        call(ptzUrl, "<tptz:ContinuousMove><tptz:ProfileToken>" + esc(profileToken) + "</tptz:ProfileToken>"
                + "<tptz:Velocity><tt:PanTilt x=\"" + fmt(x) + "\" y=\"" + fmt(y) + "\"/></tptz:Velocity>"
                + "</tptz:ContinuousMove>", true);
    }

    public void stop() throws IOException {
        requirePtz();
        call(ptzUrl, "<tptz:Stop><tptz:ProfileToken>" + esc(profileToken) + "</tptz:ProfileToken>"
                + "<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom></tptz:Stop>", true);
    }

    public List<Preset> getPresets() throws IOException {
        requirePtz();
        Document d = call(ptzUrl, "<tptz:GetPresets><tptz:ProfileToken>" + esc(profileToken) + "</tptz:ProfileToken></tptz:GetPresets>", true);
        List<Preset> res = new ArrayList<Preset>();
        NodeList nl = d.getElementsByTagNameNS("*", "Preset");
        for (int i = 0; i < nl.getLength(); i++) {
            Element e = (Element) nl.item(i);
            Preset p = new Preset();
            p.token = e.getAttribute("token");
            Element n = firstChild(e, "Name");
            p.name = n != null ? n.getTextContent().trim() : null;
            res.add(p);
        }
        return res;
    }

    public void gotoPreset(String token) throws IOException {
        requirePtz();
        call(ptzUrl, "<tptz:GotoPreset><tptz:ProfileToken>" + esc(profileToken) + "</tptz:ProfileToken>"
                + "<tptz:PresetToken>" + esc(token) + "</tptz:PresetToken></tptz:GotoPreset>", true);
    }

    public void gotoHome() throws IOException {
        requirePtz();
        call(ptzUrl, "<tptz:GotoHomePosition><tptz:ProfileToken>" + esc(profileToken) + "</tptz:ProfileToken></tptz:GotoHomePosition>", true);
    }

    private void requirePtz() throws IOException {
        if (ptzUrl == null) throw new IOException("Camera does not expose ONVIF PTZ");
    }

    /* ---------------- Night vision ---------------- */

    /** Returns AUTO / ON (day, IR filter in) / OFF (night, IR filter out), or null. */
    public String getIrCut() throws IOException {
        if (imagingUrl == null || videoSourceToken == null) return null;
        Document d = call(imagingUrl, "<timg:GetImagingSettings><timg:VideoSourceToken>" + esc(videoSourceToken)
                + "</timg:VideoSourceToken></timg:GetImagingSettings>", true);
        Element e = first(d, "IrCutFilter");
        return e != null ? e.getTextContent().trim() : null;
    }

    /**
     * mode: AUTO, ON (colour/day), OFF (infrared/night).
     * Tries Imaging service first, then PTZ auxiliary IR lamp command.
     */
    public void setIrCut(String mode) throws IOException {
        IOException first = null;
        if (imagingUrl != null && videoSourceToken != null) {
            try {
                call(imagingUrl, "<timg:SetImagingSettings><timg:VideoSourceToken>" + esc(videoSourceToken)
                        + "</timg:VideoSourceToken><timg:ImagingSettings><tt:IrCutFilter>" + mode
                        + "</tt:IrCutFilter></timg:ImagingSettings><timg:ForcePersistence>true</timg:ForcePersistence>"
                        + "</timg:SetImagingSettings>", true);
                return;
            } catch (IOException e) {
                first = e;
            }
        }
        if (ptzUrl != null) {
            String aux = mode.equals("OFF") ? "On" : mode.equals("ON") ? "Off" : "Auto";
            try {
                call(ptzUrl, "<tptz:SendAuxiliaryCommand><tptz:ProfileToken>" + esc(profileToken)
                        + "</tptz:ProfileToken><tptz:AuxiliaryData>tt:IRLamp|" + aux
                        + "</tptz:AuxiliaryData></tptz:SendAuxiliaryCommand>", true);
                return;
            } catch (IOException e) {
                if (first == null) first = e;
            }
        }
        throw first != null ? first : new IOException("Camera does not expose night-vision control over ONVIF");
    }

    /* ---------------- SOAP plumbing ---------------- */

    private Document call(String url, String body, boolean auth) throws IOException {
        String env = envelope(body, auth);
        HttpResult r = post(url, env, null);
        if (r.code == 401 && r.wwwAuth != null && r.wwwAuth.toLowerCase(Locale.US).startsWith("digest")) {
            httpDigestChallenge = r.wwwAuth;
            r = post(url, envelope(body, auth), httpDigest(url));
        } else if (r.code == 401 && httpDigestChallenge != null) {
            r = post(url, envelope(body, auth), httpDigest(url));
        }
        Document d;
        try {
            d = parse(r.body);
        } catch (Exception e) {
            throw new IOException("HTTP " + r.code + " from camera (" + shortUrl(url) + ")");
        }
        Element fault = first(d, "Fault");
        if (fault != null || r.code >= 400) {
            String reason = "";
            Element t = first(d, "Text");
            if (t != null) reason = t.getTextContent().trim();
            else {
                Element v = first(d, "Value");
                if (v != null) reason = v.getTextContent().trim();
            }
            throw new IOException("ONVIF error" + (reason.length() > 0 ? ": " + reason : " (HTTP " + r.code + ")"));
        }
        return d;
    }

    private static String shortUrl(String u) {
        try { return new URL(u).getPath(); } catch (Exception e) { return u; }
    }

    private static class HttpResult {
        int code;
        String body;
        String wwwAuth;
    }

    private HttpResult post(String url, String xml, String authHeader) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(8000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8");
            if (authHeader != null) c.setRequestProperty("Authorization", authHeader);
            byte[] data = xml.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(data.length);
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.close();
            HttpResult r = new HttpResult();
            r.code = c.getResponseCode();
            r.wwwAuth = c.getHeaderField("WWW-Authenticate");
            InputStream is = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = is != null ? readAll(is) : "";
            return r;
        } finally {
            c.disconnect();
        }
    }

    private int httpNc = 0;

    private String httpDigest(String url) {
        String ch = httpDigestChallenge;
        String realm = param(ch, "realm"), nonce = param(ch, "nonce"), opaque = param(ch, "opaque"), qop = param(ch, "qop");
        String uri;
        try { uri = new URL(url).getFile(); } catch (Exception e) { uri = "/"; }
        String ha1 = RtspClient.md5(user + ":" + realm + ":" + pass);
        String ha2 = RtspClient.md5("POST:" + uri);
        StringBuilder sb = new StringBuilder("Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce + "\", uri=\"" + uri + "\"");
        if (qop != null && qop.contains("auth")) {
            httpNc++;
            String ncs = String.format(Locale.US, "%08x", httpNc);
            String cnonce = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            String resp = RtspClient.md5(ha1 + ":" + nonce + ":" + ncs + ":" + cnonce + ":auth:" + ha2);
            sb.append(", qop=auth, nc=").append(ncs).append(", cnonce=\"").append(cnonce).append("\", response=\"").append(resp).append('"');
        } else {
            sb.append(", response=\"").append(RtspClient.md5(ha1 + ":" + nonce + ":" + ha2)).append('"');
        }
        if (opaque != null) sb.append(", opaque=\"").append(opaque).append('"');
        return sb.toString();
    }

    private static String param(String h, String name) {
        Matcher m = Pattern.compile(name + "=\"([^\"]*)\"", Pattern.CASE_INSENSITIVE).matcher(h);
        if (m.find()) return m.group(1);
        m = Pattern.compile(name + "=([^,\\s]*)", Pattern.CASE_INSENSITIVE).matcher(h);
        return m.find() ? m.group(1) : null;
    }

    private String envelope(String body, boolean auth) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope ").append(NS).append(">");
        if (auth && user != null && user.length() > 0) {
            try {
                byte[] nonce = new byte[16];
                new SecureRandom().nextBytes(nonce);
                SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("UTC"));
                String created = f.format(new Date(System.currentTimeMillis() + clockOffsetMs));
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                sha1.update(nonce);
                sha1.update(created.getBytes("UTF-8"));
                sha1.update((pass == null ? "" : pass).getBytes("UTF-8"));
                String digest = Base64.encodeToString(sha1.digest(), Base64.NO_WRAP);
                sb.append("<s:Header><Security s:mustUnderstand=\"1\" xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\">")
                        .append("<UsernameToken><Username>").append(esc(user)).append("</Username>")
                        .append("<Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">")
                        .append(digest).append("</Password>")
                        .append("<Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-soap-message-security-1.0#Base64Binary\">")
                        .append(Base64.encodeToString(nonce, Base64.NO_WRAP)).append("</Nonce>")
                        .append("<Created xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">")
                        .append(created).append("</Created></UsernameToken></Security></s:Header>");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        sb.append("<s:Body>").append(body).append("</s:Body></s:Envelope>");
        return sb.toString();
    }

    /* ---------------- WS-Discovery ---------------- */

    /** Multicast probe for ONVIF devices on the LAN. Returns device service URLs. */
    public static List<String> discover(int timeoutMs) {
        Set<String> found = new LinkedHashSet<String>();
        DatagramSocket sock = null;
        try {
            String probe = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" "
                    + "xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" "
                    + "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" "
                    + "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">"
                    + "<e:Header><w:MessageID>uuid:" + UUID.randomUUID() + "</w:MessageID>"
                    + "<w:To e:mustUnderstand=\"true\">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>"
                    + "<w:Action e:mustUnderstand=\"true\">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>"
                    + "</e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>";
            byte[] data = probe.getBytes("UTF-8");
            sock = new DatagramSocket();
            sock.setBroadcast(true);
            sock.setSoTimeout(500);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            for (int i = 0; i < 2; i++) sock.send(new DatagramPacket(data, data.length, group, 3702));
            long end = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[65535];
            Pattern xp = Pattern.compile("XAddrs>([^<]+)<");
            while (System.currentTimeMillis() < end) {
                try {
                    DatagramPacket pk = new DatagramPacket(buf, buf.length);
                    sock.receive(pk);
                    String resp = new String(pk.getData(), 0, pk.getLength(), "UTF-8");
                    Matcher m = xp.matcher(resp);
                    while (m.find()) {
                        for (String a : m.group(1).trim().split("\\s+")) {
                            // prefer IPv4 addresses
                            if (a.startsWith("http://") && !a.contains("[")) found.add(a);
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "discovery failed", e);
        } finally {
            if (sock != null) sock.close();
        }
        return new ArrayList<String>(found);
    }

    /* ---------------- XML helpers ---------------- */

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        DocumentBuilder b = f.newDocumentBuilder();
        return b.parse(new ByteArrayInputStream(xml.getBytes("UTF-8")));
    }

    private static Element first(Document d, String local) {
        NodeList nl = d.getElementsByTagNameNS("*", local);
        return nl.getLength() > 0 ? (Element) nl.item(0) : null;
    }

    private static Element firstChild(Element parent, String local) {
        NodeList nl = parent.getElementsByTagNameNS("*", local);
        return nl.getLength() > 0 ? (Element) nl.item(0) : null;
    }

    private static int intOf(Element e, String local) {
        Element c = firstChild(e, local);
        return c != null ? Integer.parseInt(c.getTextContent().trim()) : 0;
    }

    private static String xaddr(Document d, String service) {
        NodeList nl = d.getElementsByTagNameNS("*", service);
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element) {
                Element x = firstChild((Element) n, "XAddr");
                if (x != null && x.getTextContent().trim().length() > 0) return x.getTextContent().trim();
            }
        }
        return null;
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = is.read(b)) > 0) bo.write(b, 0, n);
        is.close();
        return bo.toString("UTF-8");
    }

    private static String fmt(float v) {
        return String.format(Locale.US, "%.2f", v);
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
