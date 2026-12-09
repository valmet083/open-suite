package opensuite.proxy;

import opensuite.core.Bytes;
import opensuite.core.Debug;
import opensuite.core.HttpClient;
import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.core.Os;
import opensuite.core.Settings;
import opensuite.spider.Cdp;
import opensuite.spider.Cdp.JsonValue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Draws a stored response the way a browser shows it, for the message
 * editor's Render view.
 *
 * <p>One browser without a window is kept for all the editors. A response is
 * drawn in a browsing context of its own. A view that goes on looking at the
 * page ({@link Page#watch}) is sent a new picture whenever what the page shows
 * changes, and the context is thrown away when the view lets go
 * ({@link Page#cancel}); otherwise it goes once the first picture is taken.
 * A page nobody looks at holds no memory in the browser and none of its
 * scripts go on running.
 *
 * <p><b>What the page can reach.</b> The browser never opens a connection of
 * its own. Its proxy is a port of this process that closes every connection,
 * and no name is resolved. Every request the page or a worker of it makes is
 * stopped before it is sent and handed here:
 *
 * <ul>
 *   <li>the page itself is answered with the stored response;
 *   <li>an {@code http} or {@code https} address that was fetched for a page
 *       before is answered with what was fetched then;
 *   <li>anything else is refused, unless Settings > User interface > Message
 *       editor > HTML rendering allows additional requests. Then an
 *       {@code http} or {@code https} address is fetched with the suite's own
 *       {@link HttpClient}, so the upstream proxy, SOCKS and TLS settings
 *       apply, and any other scheme is refused. A frame, or a move to another
 *       page, is not loaded either way.
 * </ul>
 *
 * <p>The browser is controlled over a pair of pipes only this process holds.
 * On Windows, which has none a shell could hand over, it is the browser's
 * debugging socket on this machine, and a page's request to that port is
 * refused whatever machine it names.
 *
 * <p>Scripts run as they do in a browser, with additional requests off or on.
 * Where the system does not permit the browser's sandbox, the browser is not
 * started until Settings > Tools > Browser allows it to run without one.
 */
public final class RenderBrowser {
    private RenderBrowser() {}

    /** A response to draw, and the width to draw it at. */
    public static final class Page {
        final String url;
        final HttpMessage response;
        final int width;
        final double scale;
        final boolean fetch;
        private final CompletableFuture<Void> stop = new CompletableFuture<>();
        private volatile Consumer<Shot> watcher;
        private volatile Consumer<Boolean> lost;
        private final AtomicBoolean gone = new AtomicBoolean();

        /** Let go of this page: the view has moved on to another, or is no longer looked at. */
        public void cancel() { stop.complete(null); }
        boolean cancelled() { return stop.isDone(); }

        /**
         * Keep the page open after its first picture, until {@link #cancel}:
         * each later picture of it is handed to {@code later}, on a thread of
         * the browser's.
         */
        public Page watch(Consumer<Shot> later) { watcher = later; return this; }

        /**
         * What to do if a page that is watched is lost: no more pictures of
         * it come. Told true when the page brought its own part of the
         * browser down, false when the browser closed under it. Run once, on
         * a thread of the browser's.
         */
        public Page whenLost(Consumer<Boolean> then) { lost = then; return this; }

        void lost(boolean own) {
            Consumer<Boolean> then = lost;
            if (then != null && !cancelled() && gone.compareAndSet(false, true)) then.accept(own);
        }

        /**
         * @param url      the address the response came from, which relative addresses in it are read against
         * @param width    the view's width, in the page's own (CSS) pixels
         * @param scale    screen dots to a CSS pixel
         * @param fetch    whether the page may have what it names fetched
         */
        public Page(String url, HttpMessage response, int width, double scale, boolean fetch) {
            this.url = url;
            this.response = response;
            this.width = Math.max(320, Math.min(width, MAX_WIDTH));
            this.scale = scale < 1 ? 1 : Math.min(scale, 3);
            this.fetch = fetch;
        }
    }

    /** The picture of a page: its first {@link #HEIGHT} pixels, at the width asked for. */
    public static final class Shot {
        public final BufferedImage image;
        /** Screen dots to a CSS pixel in {@link #image}. */
        public final double scale;
        Shot(BufferedImage image, double scale) { this.image = image; this.scale = scale; }
    }

    /** Why a page could not be drawn by the browser. */
    public static final class Unavailable extends Exception {
        /** Whether the browser is there and refused to start for want of its sandbox. */
        public final boolean sandbox;
        /** Whether it is this response the browser does not show, the browser itself being well. */
        public final boolean page;
        Unavailable(String why, boolean sandbox) { this(why, sandbox, false); }
        Unavailable(String why, boolean sandbox, boolean page) { super(why); this.sandbox = sandbox; this.page = page; }
    }

    static final int MAX_WIDTH = 4096;
    /** How much of a page is drawn, from its top, in the page's own (CSS) pixels. */
    public static final int HEIGHT = 1200;
    /** How long a page is given to load, and then for what its scripts ask for afterwards. */
    static volatile long loadMs = 10_000, settleMs = 3_000;
    private static final long QUIET_MS = 300;
    /** A page that is watched waits this long at most before its first picture: what comes later is in the next. */
    private static final long WATCHED_SETTLE_MS = 1_000;
    /** The least time between two pictures of a page that keeps changing. */
    private static final long FRAME_MS = 100;
    /** The browser is closed when nothing has been drawn for this long. */
    static volatile long idleMs = 120_000;

    /** For the tests: the debugging socket in place of the pipes, as on Windows. */
    static volatile boolean viaSocket = Os.WINDOWS;
    /** Requests a page made to the browser's own debugging port, each of which was refused. */
    static final AtomicInteger refusedOwnPort = new AtomicInteger();

    /** True if there is a browser to draw with. */
    public static boolean available() { return EmbeddedBrowser.available(); }

    /**
     * Whether a response is one the Render view shows: not one with nothing
     * in it, one sent to be saved rather than shown, or JSON.
     */
    public static boolean shows(HttpMessage response) {
        if (response == null || response.isRequest() || response.body().length == 0) return false;
        String saved = response.header("Content-Disposition");
        if (saved != null && saved.trim().toLowerCase(Locale.ROOT).startsWith("attachment")) return false;
        String type = response.header("Content-Type");
        if (type == null) return true;
        int end = type.indexOf(';');
        String media = (end < 0 ? type : type.substring(0, end)).trim().toLowerCase(Locale.ROOT);
        return !(media.equals("application/json") || media.equals("text/json") || media.endsWith("+json"));
    }

    /**
     * The largest response a page is handed, unpacked: the reference's limit,
     * or less where there is little memory. A larger one fails, as a request
     * the network refused.
     */
    static int maxFetched() {
        return maxFetched(Runtime.getRuntime().maxMemory());
    }

    static int maxFetched(long memory) {
        return (int) Math.min(75L << 20, Math.max(4L << 20, memory / 16));
    }

    /** Thrown for a response whose body is packed in a way that cannot be undone here. */
    static final class Packed extends RuntimeException {
        Packed() { super("the response's Content-Encoding cannot be undone", null, false, false); }
    }

    /** Thrown for a response that is larger than a page is handed. */
    static final class TooLarge extends RuntimeException {
        TooLarge() { super("the response is larger than a page is handed", null, false, false); }
    }

    // ---- what has been fetched before ----

    /**
     * What may be held in memory of what pages had fetched. With a store on disk that is the list of
     * addresses alone and the responses are in the file, as many as were fetched; without one the
     * responses count too, and the least lately used go.
     */
    static final long KEEP_LISTED = 16L << 20;
    static final long KEEP_BYTES = 64L << 20;
    /** An address longer than this is known by its digest. */
    static final int KEEP_ADDRESS = 2048;
    /** What one address costs to list, besides its own length. */
    private static final int LISTING = 160;
    /** Nothing more is written to the disk when less than this would be left free on it. */
    private static final long DISK_SPARE = 1L << 30;

    /** What is kept for one address: the response itself, or where it is in the file. */
    static final class Kept {
        private final HttpMessage held;
        private final opensuite.core.ProjectStore in;
        private final long at;
        private final int length;
        private final long cost;

        private Kept(String key, HttpMessage held, opensuite.core.ProjectStore in, long at, int length) {
            this.held = held;
            this.in = in;
            this.at = at;
            this.length = length;
            this.cost = LISTING + 2L * key.length() + (held == null || held == TOO_LARGE ? 0 : held.length());
        }

        /** Whether all that is kept is that the response was too large to hand to a page. */
        boolean tooLarge() { return held == TOO_LARGE; }

        /** The response, read back if it is in the file; null if it can no longer be read. */
        HttpMessage response() {
            if (held != null) return held;
            try { return new HttpMessage(in.readBody(at, length)); }
            catch (IOException | RuntimeException e) { return null; }
        }
    }

    /** What was fetched for a page, by address, least lately used first. */
    private static final java.util.LinkedHashMap<String, Kept> KEPT = new java.util.LinkedHashMap<>(64, 0.75f, true);
    private static long keptCost;
    /** Raised each time everything is forgotten: what was being fetched before that is not kept after it. */
    private static int era;
    private static java.nio.file.Path keepIn;
    private static opensuite.core.ProjectStore disk;
    /** Kept in place of a response that was too large, so that it is not asked for again. */
    private static final HttpMessage TOO_LARGE = new HttpMessage("HTTP/1.1 502 Too Large\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));

    /** Whether what is kept for an address is only that its response was too large to hand to a page. */
    static boolean tooLarge(HttpMessage kept) { return kept == TOO_LARGE; }

    /**
     * Keep what pages fetch in a file of its own under {@code dir}, as recorded traffic is kept,
     * rather than in memory. The file is new each time everything is forgotten and gone on exit.
     */
    public static void keepOnDisk(java.nio.file.Path dir) {
        synchronized (KEPT) { keepIn = dir; }
        forget();
    }

    /** The file what is fetched goes to, opened when first written to; null when there is none to be had. */
    private static opensuite.core.ProjectStore disk() {
        if (disk != null || keepIn == null) return disk;
        try {
            java.nio.file.Files.createDirectories(keepIn);
            java.nio.file.Path f = java.nio.file.Files.createTempFile(keepIn, "render-", ".store");
            f.toFile().deleteOnExit();
            disk = new opensuite.core.ProjectStore(f, 1);
        } catch (IOException | RuntimeException e) {
            Debug.log("render: no file to keep what pages fetch in, so it is kept in memory: " + e);
            keepIn = null;
        }
        return disk;
    }

    /** Closing writes the file out first, which takes as long as the file is large: not done while the list is held. */
    private static void closed(opensuite.core.ProjectStore was) {
        if (was == null) return;
        try { was.close(); } catch (IOException ignored) { }
        try { java.nio.file.Files.deleteIfExists(was.path()); } catch (IOException ignored) { }
    }

    private static String listedAs(String url) {
        if (url.length() <= KEEP_ADDRESS) return url;
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            return "#" + url.length() + ":" + java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /** The count that says which forgetting a fetch began after. */
    static int era() {
        synchronized (KEPT) { return era; }
    }

    /** Keep what an address answered, for the next page that names it. */
    static void keep(String url, HttpMessage response) {
        keep(url, response, era());
    }

    /** As {@link #keep(String, HttpMessage)}, unless everything was forgotten since {@code began}. */
    static void keep(String url, HttpMessage response, int began) {
        if (url == null || response == null) return;
        String key = listedAs(url);
        if (key == null) return;
        opensuite.core.ProjectStore to;
        synchronized (KEPT) {
            if (began != era) return;
            to = response == TOO_LARGE ? null : disk();
        }
        Kept k;
        if (to != null) {
            // Written outside the lock: the browser's reader asks what is listed, and is not to wait on the disk.
            // A thread that has been told to stop would close the file under everyone by writing to it.
            boolean stopped = Thread.interrupted();
            try {
                if (to.path().toFile().getUsableSpace() - response.length() < DISK_SPARE) return;
                k = new Kept(key, null, to, to.append(opensuite.core.ProjectStore.BODY, response.raw()), response.length());
            } catch (IOException | RuntimeException e) {
                Debug.log("render: could not write what a page fetched: " + e);
                // The file was closed under the write and nothing in it can be read back: all of it is let go,
                // and the next response is kept in a new one.
                if (e instanceof java.nio.channels.ClosedChannelException) forget(to);
                return;
            } finally {
                if (stopped) Thread.currentThread().interrupt();
            }
        } else {
            k = new Kept(key, response, null, 0, response.length());
            if (k.cost > KEEP_BYTES) return;
        }
        synchronized (KEPT) {
            // Forgotten while it was being written: the file it went to is gone with the rest.
            if (began != era) return;
            Kept was = KEPT.put(key, k);
            keptCost += k.cost - (was == null ? 0 : was.cost);
            long most = keepIn != null ? KEEP_LISTED : KEEP_BYTES;
            for (java.util.Iterator<Kept> it = KEPT.values().iterator(); keptCost > most && it.hasNext(); ) {
                keptCost -= it.next().cost;
                it.remove();
            }
        }
    }

    /** What is kept for an address, without reading it back; null if nothing is. */
    static Kept listed(String url) {
        String key = url == null ? null : listedAs(url);
        synchronized (KEPT) { return key == null ? null : KEPT.get(key); }
    }

    /** What an address answered when it was last fetched for a page, or null. */
    static HttpMessage kept(String url) {
        Kept k = listed(url);
        return k == null ? null : k.response();
    }

    /** Forget everything that was fetched for pages. */
    public static void forget() { forget(null); }

    /** The same, and when a file is given only while it is still the one being written. */
    private static void forget(opensuite.core.ProjectStore only) {
        opensuite.core.ProjectStore was;
        synchronized (KEPT) {
            if (only != null && disk != only) return;
            era++;
            KEPT.clear();
            keptCost = 0;
            was = disk;
            disk = null;
        }
        closed(was);
    }

    // ---- what a request of the page's is answered with ----

    enum Verdict {
        /** The page itself: answered with the stored response. */
        STORED,
        /** Fetched by the suite and handed to the page. */
        FETCH,
        /** Failed, as a request the network refused. */
        REFUSE,
        /** A page asked for in place of this one, or in a frame of it: answered with nothing to show, so what is there stays. */
        STAY
    }

    /**
     * What becomes of a request the page makes.
     *
     * @param type      the kind of thing asked for, as the browser names it (Document, Image, Script, ...)
     * @param first     whether this is the first request, which is the page itself
     * @param fetch     whether additional requests are allowed
     * @param ownPort   the browser's own debugging port, or 0 when it has none
     */
    static Verdict verdict(String url, String type, boolean first, boolean fetch, int ownPort) {
        if (first) return Verdict.STORED;
        if (type == null) return Verdict.REFUSE;
        // A frame, or the page moving itself elsewhere: the view shows the response and nothing else.
        // Failing it would have the browser put its error page there instead.
        if (type.equals("Document")) return Verdict.STAY;
        // Not needed to draw a page, and each tells a server that the page was looked at.
        if (type.equals("Ping") || type.equals("CSPViolationReport") || type.equals("WebSocket")) return Verdict.REFUSE;
        if (!fetch) return Verdict.REFUSE;
        Address a = Address.parse(url);
        if (a == null) return Verdict.REFUSE;   // file:, jar:, ftp:, anything but http and https
        // A response from nowhere stands at a name that is no one's: what it names beside itself is not looked up.
        String named = a.host.toLowerCase(Locale.ROOT);
        while (named.endsWith(".")) named = named.substring(0, named.length() - 1);
        if (named.equals("invalid") || named.endsWith(".invalid")) return Verdict.REFUSE;
        // By the port alone: this machine has more names and numbers than can be listed.
        if (ownPort > 0 && a.port == ownPort) { refusedOwnPort.incrementAndGet(); return Verdict.REFUSE; }
        return Verdict.FETCH;
    }

    /**
     * Whether a request is one a page's picture has no use for, going by how
     * the browser asks: the page's icon, which a tab shows and a picture does
     * not, and the script of a service worker, which would outlive the page.
     * The browser gives both as requests of no particular kind, as it does a
     * worker's script, which is wanted.
     *
     * @param accept         the request's Accept header
     * @param serviceWorker  the request's Service-Worker header
     */
    static boolean unwanted(String type, String accept, String serviceWorker) {
        if (!"Other".equals(type)) return false;
        return serviceWorker != null || (accept != null && accept.trim().toLowerCase(Locale.ROOT).startsWith("image/"));
    }

    /** An http or https address, taken apart without correcting it. */
    static final class Address {
        final boolean secure;
        final String host;
        final int port;
        /** The path and query, as sent on the request line. */
        final String target;

        private Address(boolean secure, String host, int port, String target) {
            this.secure = secure; this.host = host; this.port = port; this.target = target;
        }

        /** Null for anything that is not a whole http or https address. */
        static Address parse(String url) {
            if (url == null) return null;
            String lower = url.toLowerCase(Locale.ROOT);
            boolean secure;
            int at;
            if (lower.startsWith("http://")) { secure = false; at = 7; }
            else if (lower.startsWith("https://")) { secure = true; at = 8; }
            else return null;
            int end = url.length();
            for (int i = at; i < url.length(); i++) {
                char c = url.charAt(i);
                if (c == '/' || c == '?' || c == '#') { end = i; break; }
            }
            String authority = url.substring(at, end);
            int user = authority.lastIndexOf('@');
            if (user >= 0) authority = authority.substring(user + 1);
            String host = authority;
            int port = secure ? 443 : 80;
            int colon = authority.lastIndexOf(':');
            if (colon >= 0 && colon > authority.lastIndexOf(']')) {
                host = authority.substring(0, colon);
                String p = authority.substring(colon + 1);
                if (!p.isEmpty()) {
                    try { port = Integer.parseInt(p); } catch (NumberFormatException e) { return null; }
                    if (port < 1 || port > 65535) return null;
                }
            }
            if (host.isEmpty()) return null;
            for (int i = 0; i < host.length(); i++) if (host.charAt(i) <= ' ') return null;
            String rest = url.substring(end);
            int hash = rest.indexOf('#');
            if (hash >= 0) rest = rest.substring(0, hash);
            if (rest.isEmpty()) rest = "/";
            else if (rest.charAt(0) == '?') rest = "/" + rest;
            for (int i = 0; i < rest.length(); i++) if (rest.charAt(i) <= ' ') return null;
            return new Address(secure, host, port, rest);
        }

        HttpService service() {
            String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            return new HttpService(h, port, secure);
        }


        String hostHeader() { return port == (secure ? 443 : 80) ? host : host + ":" + port; }
    }

    /**
     * The address to show a response at: its service and the request's target,
     * so that what the page names relative to itself is read as the server
     * meant. Null when there is nothing to go by.
     */
    public static String addressOf(HttpService service, HttpMessage request) {
        if (service == null || service.host().isEmpty()) return null;
        String host = service.host().indexOf(':') >= 0 && !service.host().startsWith("[") ? "[" + service.host() + "]" : service.host();
        String base = service.protocol() + "://" + host + (service.defaultPort() ? "" : ":" + service.port());
        String target = request == null || !request.isRequest() ? "/" : request.requestTarget();
        if (target == null || target.isEmpty()) target = "/";
        // A proxy-style request line names the whole address.
        if (Address.parse(target) != null) target = Address.parse(target).target;
        if (target.charAt(0) != '/') target = "/";
        String url = base + target;
        return Address.parse(url) == null ? base + "/" : url;
    }

    /** Headers that describe how the bytes travelled, or that would have the browser do something other than show the page. */
    private static boolean dropped(String name, boolean page) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.isEmpty() || n.charAt(0) == ':') return true;
        if (n.equals("content-length") || n.equals("transfer-encoding") || n.equals("connection") || n.equals("keep-alive")
                || n.equals("proxy-connection") || n.equals("trailer") || n.equals("upgrade")
                || n.equals("www-authenticate") || n.equals("proxy-authenticate")) return true;
        return page && (n.equals("location") || n.equals("refresh") || n.equals("content-disposition"));
    }

    /**
     * The answer the browser is given for a response: its status, headers and
     * body as JSON for {@code Fetch.fulfillRequest}. The page itself is always
     * given as found (200), so a redirect's or an error's own body is what is
     * shown.
     */
    static String answer(String requestId, HttpMessage response, boolean page) {
        return new String(answerOf(requestId, unpacked(response), page), StandardCharsets.UTF_8);
    }

    /**
     * A response with its body as a page is to read it. A body that will not
     * unpack is left as it was received.
     *
     * @throws TooLarge when the body is, or unpacks to, more than a page is handed
     */
    static HttpMessage unpacked(HttpMessage response) {
        int most = maxFetched();
        if (response.body().length > most) throw new TooLarge();
        String how = response.header("Content-Encoding");
        if (how == null || response.body().length == 0 || asSent(how)) return response;
        byte[] plain;
        try {
            plain = HttpClient.decodeBody(how, response.body(), most);
        } catch (HttpClient.BodyTooLarge e) {
            throw new TooLarge();
        } catch (IOException | LinkageError e) {
            Debug.log("render view: a body did not unpack: " + e);
            throw new Packed();
        }
        // The browser takes a body as it is to be read: one packed in a way that is not undone here would be drawn as its bytes.
        if (plain == null) throw new Packed();
        HttpMessage m = response.copy();
        m.removeHeader("Content-Encoding");
        m.setBody(plain);
        return m;
    }

    /** Whether a Content-Encoding names no packing at all: nothing, or "identity". */
    static boolean asSent(String encoding) {
        for (String part : encoding.split(",")) {
            String e = part.strip();
            if (!e.isEmpty() && !e.equalsIgnoreCase("identity")) return false;
        }
        return true;
    }

    private static byte[] answerOf(String requestId, HttpMessage m, boolean page) {
        int status = m.statusCode();
        if (page || status < 100 || status > 599) status = 200;
        StringBuilder b = new StringBuilder(512);
        b.append("{\"requestId\":\"").append(Cdp.jsonEscape(requestId)).append("\",\"responseCode\":").append(status)
         .append(",\"responseHeaders\":[");
        boolean any = false;
        List<String> lines = m.headerLines();
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim(), value = line.substring(colon + 1).trim();
            if (dropped(name, page) || !token(name) || !plain(value)) continue;
            if (any) b.append(',');
            any = true;
            b.append("{\"name\":\"").append(Cdp.jsonEscape(name)).append("\",\"value\":\"").append(Cdp.jsonEscape(value)).append("\"}");
        }
        b.append("],\"body\":\"");
        // The body is written once, into the message itself.
        byte[] head = b.toString().getBytes(StandardCharsets.UTF_8), body = m.body();
        long size = head.length + 4L * ((body.length + 2) / 3) + 2;
        if (size > Integer.MAX_VALUE - 16) throw new TooLarge();
        byte[] out = new byte[(int) size];
        System.arraycopy(head, 0, out, 0, head.length);
        int[] at = { head.length };
        try (OutputStream into = Base64.getEncoder().wrap(new OutputStream() {
            @Override public void write(int one) { out[at[0]++] = (byte) one; }
            @Override public void write(byte[] from, int off, int len) { System.arraycopy(from, off, out, at[0], len); at[0] += len; }
        })) {
            into.write(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        out[at[0]++] = '"';
        out[at[0]++] = '}';
        return out;
    }

    private static boolean token(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= ' ' || c >= 127 || "()<>@,;:\\\"/[]?={}".indexOf(c) >= 0) return false;
        }
        return !name.isEmpty();
    }

    private static boolean plain(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < ' ' && c != '\t') || c == 127) return false;
        }
        return true;
    }

    /**
     * The request the suite sends for an address a page named. It is the same
     * whatever the page asked for and however: a GET that says nothing the
     * page chose, so that a page decides which address is fetched and no more.
     *
     * @param userAgent  what the browser calls itself, or null
     * @param hints      what else it says of itself to a site it trusts, header by header; may be null
     */
    static HttpMessage request(Address a, String userAgent, Map<String, String> hints) {
        StringBuilder b = new StringBuilder();
        b.append("GET ").append(a.target).append(" HTTP/1.1\r\n");
        b.append("Host: ").append(a.hostHeader()).append("\r\n");
        b.append("Cache-Control: max-age=0\r\n");
        if (hints != null) for (Map.Entry<String, String> h : hints.entrySet()) {
            if (token(h.getKey()) && h.getValue() != null && plain(h.getValue())) b.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        b.append("Accept-Language: en-US;q=0.9,en;q=0.8\r\n");
        if (userAgent != null && plain(userAgent)) b.append("User-Agent: ").append(userAgent).append("\r\n");
        b.append("Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7\r\n");
        b.append("Sec-Fetch-Site: none\r\nSec-Fetch-Mode: navigate\r\nSec-Fetch-User: ?1\r\nSec-Fetch-Dest: document\r\n");
        b.append("Accept-Encoding: gzip, deflate, br\r\n");
        b.append("Connection: close\r\n\r\n");
        return new HttpMessage(b.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    /** How many requests one request of a page may become, each sent on by the last, before it is given up: the reference's number. */
    static final int MAX_HOPS = 10;

    /**
     * Where a response sends its reader on to, or null when it does not. An
     * address this cannot make sense of is given back as written, to be refused.
     */
    static String moved(String at, HttpMessage response) {
        int status = response.statusCode();
        if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) return null;
        String to = response.header("Location");
        if (to == null || to.isBlank()) return null;
        to = to.trim();
        int hash = to.indexOf('#');
        if (hash >= 0) to = to.substring(0, hash);
        // A space in an address is sent spelt out.
        to = to.replace(" ", "%20");
        at = rooted(at);
        try { return new java.net.URI(at).resolve(to).toString(); }
        catch (Exception e) { return against(at, to); }
    }

    /**
     * An address with nothing after its host, given the "/" a browser reads it with. Without it
     * {@link java.net.URI} puts a name read against "http://b.example" straight after the host: "http://b.examplec".
     */
    static String rooted(String at) {
        int scheme = at.indexOf("://");
        if (scheme < 0) return at;
        for (int i = scheme + 3; i < at.length(); i++) {
            char c = at.charAt(i);
            if (c == '/') return at;
            if (c == '?' || c == '#') return at.substring(0, i) + "/" + at.substring(i);
        }
        return at + "/";
    }

    /**
     * An address read against the one it was found at, for the addresses
     * {@link java.net.URI} will not take (one with a {@code |} in it, say):
     * put together as written, with its dots worked out.
     */
    private static String against(String at, String to) {
        if (to.matches("(?s)^[A-Za-z][A-Za-z0-9+.-]*:.*")) return to;
        int scheme = at.indexOf("://");
        if (scheme < 0) return to;
        if (to.startsWith("//")) return at.substring(0, scheme + 1) + to;
        int from = at.length();
        for (int i = scheme + 3; i < at.length(); i++) {
            char c = at.charAt(i);
            if (c == '/' || c == '?' || c == '#') { from = i; break; }
        }
        String origin = at.substring(0, from), rest = at.substring(from);
        int cut = rest.indexOf('#');
        if (cut >= 0) rest = rest.substring(0, cut);
        if (to.isEmpty()) return origin + (rest.isEmpty() ? "/" : rest);
        if (to.startsWith("/")) return origin + to;
        int query = rest.indexOf('?');
        String path = query >= 0 ? rest.substring(0, query) : rest;
        if (path.isEmpty()) path = "/";
        if (to.startsWith("?")) return origin + path + to;
        String joined = path.substring(0, path.lastIndexOf('/') + 1) + to, tail = "";
        int q = joined.indexOf('?');
        if (q >= 0) { tail = joined.substring(q); joined = joined.substring(0, q); }
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        String[] segments = joined.split("/", -1);
        for (int i = 1; i < segments.length; i++) {
            String s = segments[i];
            boolean last = i == segments.length - 1;
            if (s.equals(".")) { if (last) parts.add(""); }
            else if (s.equals("..")) { parts.pollLast(); if (last) parts.add(""); }
            else parts.add(s);
        }
        return origin + "/" + String.join("/", parts) + tail;
    }

    /**
     * Fetch an address for a page, following where it is sent on. The suite
     * follows, not the browser, so the page gets the last response at the
     * address it asked for. Each address on the way is asked about as the
     * first was, and only the last response is kept, at its own address.
     * Null when nothing came of it.
     */
    static HttpMessage fetched(String url, String userAgent, Map<String, String> hints, int ownPort) {
        return fetched(url, userAgent, hints, ownPort, null);
    }

    /** @param cancel  ends the request, on whichever connection it is out on or opening, when the page is let go; may be null */
    static HttpMessage fetched(String url, String userAgent, Map<String, String> hints, int ownPort, HttpClient.Cancel cancel) {
        String at = url;
        int began = era();
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            if (hop > 0 && verdict(at, "Other", false, true, ownPort) != Verdict.FETCH) return null;
            Address a = Address.parse(at);
            if (a == null) return null;
            // The suite's own timeouts apply, as the reference's do. A page that is let go takes its requests with it.
            HttpClient.Options opt = new HttpClient.Options();
            opt.followRedirects = false;   // followed here, so that each address is asked about
            opt.unpackGzip = false;        // unpacked as it is handed over, to no more than a page is given
            opt.cancel = cancel;
            HttpClient.Result got = new HttpClient().send(a.service(), request(a, userAgent, hints), opt);
            if (!got.ok()) return null;
            String next = moved(at, got.response);
            if (next == null) {
                // Cut short by the suite's own limit for a body, or past what a page is handed.
                boolean large = got.response.body().length > maxFetched() || (got.note != null && !got.note.isEmpty());
                // What an address answered first is what it is kept as.
                if (hop == 0 || listed(at) == null) keep(at, large ? TOO_LARGE : got.response, began);
                return large ? null : got.response;
            }
            at = next;
        }
        return null;
    }

    // ---- the browser ----

    /** The messages to and from the browser, one whole message at a time. */
    private interface Wire {
        /** One message, in the parts given, written whole before the next. */
        void send(byte[]... parts) throws IOException;
        /** The next message; null once the browser has closed. */
        String next() throws IOException;
        void close();
    }

    private static final class Running {
        Process process;
        Wire wire;
        Path profile;
        ServerSocket sink;
        File said;
        int ownPort;
        /** What the browser calls itself, less the word that says it has no window: a page is shown as a browser with one would be sent it. */
        volatile String userAgent;
        /** What it says of its make to a site it trusts, which the suite's requests say for it everywhere. */
        volatile Map<String, String> hints = Map.of();
        /** What it called itself when asked, as started. */
        String reported;
        /** The page opened to hear what the browser says of itself, and where what it sent is put. */
        volatile String asking;
        final CompletableFuture<JsonValue> told = new CompletableFuture<>();
        /** The session of the page that uses up the browser's one unasked start of another program, and what it said of it. */
        volatile String spending;
        final CompletableFuture<JsonValue> spent = new CompletableFuture<>();
        final AtomicInteger ids = new AtomicInteger();
        final Map<Integer, CompletableFuture<JsonValue>> asked = new ConcurrentHashMap<>();
        /** The pages open now, by each session that speaks for one (its own, and its workers') and by browsing context. */
        final Map<String, Job> jobs = new ConcurrentHashMap<>(), contexts = new ConcurrentHashMap<>();
        /** Set once the browser no longer answers: by its closing, or by this side closing it. */
        volatile boolean closed;
        /** When what is being written to the browser now began to be; 0 while nothing is. */
        volatile long writing;
        /** Set once its process, port and profile have been cleared away, which is done once. */
        final AtomicBoolean cleared = new AtomicBoolean();
        /** The settings the browser was started under: a change to them starts another. */
        String startedWith;
    }

    /** One page that is open. */
    private static final class Job {
        final Page page;
        volatile String context, target, session;
        final AtomicBoolean first = new AtomicBoolean(true), ended = new AtomicBoolean();
        final AtomicInteger requests = new AtomicInteger(), inFlight = new AtomicInteger();
        final CompletableFuture<Void> loaded = new CompletableFuture<>();
        volatile long lastActivity = System.currentTimeMillis();
        volatile boolean done;
        /** Set once the first picture has been handed over: later ones go to the page's watcher. */
        volatile boolean live;
        /** The browser's latest picture of the page, as it sent it. */
        volatile String latest;
        /** The last picture given to the view, so that none is given twice. */
        String handed;
        volatile long frameAt;
        /** The requests it has out now: each is ended when the page is let go, which closes its connection. */
        final java.util.Set<HttpClient.Cancel> sends = ConcurrentHashMap.newKeySet();
        /** Fetches what the page asks for, so many at a time; one page's slow answers hold up no other page. */
        final java.util.concurrent.ThreadPoolExecutor fetchers = new java.util.concurrent.ThreadPoolExecutor(
                FETCH_AT_ONCE, FETCH_AT_ONCE, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(FETCH_WAITING), task -> {
                    Thread t = new Thread(task, "opensuite-render-fetch");
                    t.setDaemon(true);
                    return t;
                });
        Job(Page page) { this.page = page; fetchers.allowCoreThreadTimeOut(true); }
    }

    /** A page's requests that are out at once, and those that may wait their turn: one more is failed, not queued. */
    static final int FETCH_AT_ONCE = 6, FETCH_WAITING = 512;

    private static volatile Running running;
    private static volatile long lastUsed;
    private static final Object LOCK = new Object();
    /** Hands a page its own response and what was kept, so that neither waits behind something being fetched. */
    private static final ExecutorService ANSWERS = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "opensuite-render-answer");
        t.setDaemon(true);
        return t;
    });
    /**
     * Megabytes that responses on their way to the browser may take at once. A response is three times
     * its size while it is written out; there is room for the largest, and some small ones beside it.
     */
    private static final int HAND_MB = 3 * ((maxFetched() >> 20) + 1) + 21;
    private static final java.util.concurrent.Semaphore HANDING = new java.util.concurrent.Semaphore(HAND_MB, true);
    /** Every browser that was started and is not yet cleared away, the one being started included. */
    private static final java.util.Set<Running> STARTED = ConcurrentHashMap.newKeySet();
    /** Set as the suite exits: nothing is started again. */
    private static volatile boolean exiting;
    private static final java.util.concurrent.ScheduledExecutorService IDLE = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opensuite-render-idle");
        t.setDaemon(true);
        return t;
    });
    /**
     * Looks for a browser that has stopped reading. On a thread of its own: a page being drawn holds the lock while
     * it writes to the browser, and whatever waits for that lock waits as long as the browser is not closed.
     */
    private static final java.util.concurrent.ScheduledExecutorService DEAF = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opensuite-render-deaf");
        t.setDaemon(true);
        return t;
    });
    /** Hands on the pictures of pages that are watched, and lets go of the pages. */
    private static final java.util.concurrent.ScheduledExecutorService FRAMES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opensuite-render-frames");
        t.setDaemon(true);
        return t;
    });
    static {
        IDLE.scheduleWithFixedDelay(RenderBrowser::closeIfIdle, 15, 15, TimeUnit.SECONDS);
        DEAF.scheduleWithFixedDelay(RenderBrowser::closeIfDeaf, 10, 10, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            exiting = true;
            shutdown();
            // A browser that was still coming up is cleared away by the thread that started it: waited for, briefly.
            for (int i = 0; i < 60 && !STARTED.isEmpty(); i++) try { Thread.sleep(50); } catch (InterruptedException e) { break; }
            forget();
        }, "opensuite-render-exit"));
    }

    /**
     * Draw a page. Blocks until its first picture is taken, so it is never
     * called on the event thread; one page is opened at a time. A page that is
     * watched stays open afterwards, until it is cancelled.
     *
     * @throws Unavailable when there is no browser, or it cannot be started or stops answering
     */
    public static Shot render(Page page, Settings settings) throws Unavailable {
        synchronized (LOCK) {
            if (page.cancelled()) throw new Unavailable("Another page was asked for.", false, true);
            Running r = started(settings);
            lastUsed = System.currentTimeMillis();
            try {
                return draw(r, page);
            } catch (Unavailable e) {
                if (!e.page) { close(r); running = null; }
                throw e;
            } catch (Exception e) {
                Debug.log("render browser: " + e);
                // One page going wrong is that page's affair: the browser is closed only if it no longer answers.
                if (answers(r)) throw new Unavailable("The browser does not show this response.", false, true);
                close(r);
                running = null;
                throw new Unavailable("The browser stopped answering.", false);
            } finally {
                lastUsed = System.currentTimeMillis();
            }
        }
    }

    private static boolean answers(Running r) {
        if (r.closed || !r.process.isAlive()) return false;
        try { ask(r, null, "Browser.getVersion", "{}", 5_000); return true; }
        catch (Exception e) { return false; }
    }

    /** Close the browser, if one is open or on its way up. It is started again when next needed. */
    public static void shutdown() {
        // Not behind the lock a page being drawn holds: the suite does not wait for a page as it exits.
        for (Running r : STARTED) close(r);
    }

    static void closeIfIdle() {
        // A page being drawn holds the lock, and sets the time of last use as it ends.
        synchronized (LOCK) {
            // A page a view is still looking at keeps the browser open.
            if (running != null && running.contexts.isEmpty() && System.currentTimeMillis() - lastUsed >= idleMs) { close(running); running = null; }
        }
    }

    /** How long the browser may leave something written to it unread before it is taken to have stopped. */
    static volatile long deafMs = 30_000;

    /** A browser that has stopped reading holds whoever writes to it: it is closed, which lets them go. */
    static void closeIfDeaf() {
        long now = System.currentTimeMillis();
        for (Running r : STARTED) {
            long since = r.writing;
            if (since != 0 && now - since >= deafMs) { Debug.log("render browser stopped reading"); close(r); }
        }
    }

    /** The debugging port of the browser that is open, or 0 when it has none. */
    static int ownPort() {
        synchronized (LOCK) { return running == null ? 0 : running.ownPort; }
    }

    /** Whether a browser is open now. */
    static boolean open() {
        synchronized (LOCK) { return running != null && !running.closed && running.process.isAlive(); }
    }

    private static Running started(Settings settings) throws Unavailable {
        if (exiting) throw new Unavailable("The suite is closing.", false);
        boolean noSandbox = settings != null && settings.getBool(BrowserFlags.NO_SANDBOX, false);
        String with = noSandbox + "|" + (settings == null || settings.getBool(BrowserFlags.GPU, true)) + "|" + viaSocket;
        if (running != null && !running.closed && running.process.isAlive() && with.equals(running.startedWith)) return running;
        if (running != null) { close(running); running = null; }
        String binary = EmbeddedBrowser.findBinary();
        if (binary == null) throw new Unavailable(EmbeddedBrowser.NO_BROWSER, false);
        if (!noSandbox && !EmbeddedBrowser.sandboxWorks()) throw new Unavailable("The system does not permit the browser's sandbox.", true);
        Long silent = SILENT.get(binary);
        if (silent != null && spends && System.currentTimeMillis() - silent < SILENT_MS) throw new Unavailable(UNSPENT, false);
        // What the browser calls itself is given to it as it starts, so the first time it is started twice:
        // once to ask, and again without the word that says it has no window.
        Identity who = KNOWN.get(binary);
        Running r = launched(binary, settings, with, noSandbox, who == null ? null : who.userAgent);
        if (who == null) {
            who = identity(r);
            if (r.closed) { close(r); throw new Unavailable("The browser could not be started.", false); }
            // Only what the browser did say is kept: one that was not heard is asked again the next time.
            if (who.asked) KNOWN.put(binary, who);
            if (who.userAgent != null && !who.userAgent.equals(r.reported)) {
                close(r);
                r = launched(binary, settings, with, noSandbox, who.userAgent);
            }
        }
        r.userAgent = who.userAgent;
        r.hints = who.hints;
        Debug.log("render browser started, controlled over " + (r.ownPort > 0 ? "its socket on port " + r.ownPort : "pipes")
                + (noSandbox ? ", without its sandbox" : ""));
        running = r;
        return r;
    }

    /** What a browser says of itself, learnt from it the first time it is started. */
    static final class Identity {
        /** What it calls itself, less the word that says it has no window; null when it did not say. */
        final String userAgent;
        /** The headers in which it names its make to a site it trusts. */
        final Map<String, String> hints;
        /** Whether the browser was heard out: false when it closed or said nothing in time. */
        final boolean asked;
        Identity(String userAgent, Map<String, String> hints, boolean asked) { this.userAgent = userAgent; this.hints = hints; this.asked = asked; }
    }

    private static final Map<String, Identity> KNOWN = new ConcurrentHashMap<>();
    private static final String[] HINTS = { "Sec-Ch-Ua", "Sec-Ch-Ua-Mobile", "Sec-Ch-Ua-Platform" };

    /** The name a browser gave, as a browser with a window would give it. */
    static String withWindow(String agent) {
        return agent == null || !plain(agent) ? null : agent.replace("HeadlessChrome/", "Chrome/");
    }

    /** An address of a kind no program on any machine takes. */
    static final String NOWHERE = "opensuite-nothing:";

    /**
     * A browser hands an address such as mailto: to the machine's program for it when a page sends itself or a
     * frame there, without asking: once, and then not again until someone has clicked or typed in it. Nobody
     * does here. So that once is used up as the browser starts, on an address nothing takes, and a page finds
     * it gone. No request is involved, so nothing else here would stop it.
     */
    private static void spend(Running r) throws Exception {
        String target = text(ask(r, null, "Target.createTarget", "{\"url\":\"about:blank\"}", 10_000).get("targetId"));
        if (target == null) throw new IOException("the browser opened no page");
        try {
            String session = text(ask(r, null, "Target.attachToTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\",\"flatten\":true}", 10_000).get("sessionId"));
            if (session == null) throw new IOException("the browser gave no session");
            r.spending = session;
            ask(r, session, "Log.enable", "{}", 10_000);
            // As a page would: an address the suite itself sends the browser to counts as typed, and is let through.
            // The first time it says nothing, or that no program takes the address. Once it refuses for want of a
            // click, and says so in the page's log, the once is gone.
            String go = "{\"expression\":\"location.href='" + spendsOn + "'\"}";
            JsonValue said = null;
            for (long until = System.currentTimeMillis() + spendMs; said == null && System.currentTimeMillis() < until; ) {
                ask(r, session, "Runtime.evaluate", go, 10_000);
                try { said = r.spent.get(100, TimeUnit.MILLISECONDS); } catch (java.util.concurrent.TimeoutException quiet) { }
            }
            // Without its word that the once is gone, a page could have the machine's mail program started.
            if (said == null) throw new Unspent();
            Debug.log("render browser: " + text(said.get("entry") == null ? null : said.get("entry").get("text")));
        } finally {
            r.spending = null;
            tell(r, null, "Target.closeTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\"}");
        }
    }
    /**
     * Whether a line of a page's log is the browser refusing the address because nobody clicked: what it says when
     * the once is gone. It also says "Not allowed to launch" of an address something else stopped, a policy of the
     * machine's for one, with the once still there, and "Failed to launch" of one no program takes; neither is this.
     */
    static boolean refusedUnasked(String says) {
        return says != null && says.contains("'" + NOWHERE + "'") && says.contains("user gesture");
    }
    /** How long the browser is given to answer, and (for the tests) the address it is sent to. */
    static volatile long spendMs = 5_000;
    static volatile String spendsOn = NOWHERE;
    static final String UNSPENT = "The browser did not say that it starts no other program for a page.";
    /** Thrown for a browser that gave no such word. */
    private static final class Unspent extends IOException {
        Unspent() { super(UNSPENT); }
    }
    /** The browsers that gave none, and when: one is not started again for every page, and is tried again after a while. */
    static final Map<String, Long> SILENT = new ConcurrentHashMap<>();
    private static final long SILENT_MS = 60_000;
    /** For the tests: whether the once is used up, and a folder for the browser to look for programs in first. */
    static volatile boolean spends = true;
    static volatile String programsFirst;

    /** The headers of a request in which a browser names its make, in the order it is asked about them. */
    static Map<String, String> hints(Map<String, String> headers) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String want : HINTS) for (Map.Entry<String, String> h : headers.entrySet()) {
            if (h.getKey().equalsIgnoreCase(want) && h.getValue() != null && plain(h.getValue())) { out.put(want, h.getValue()); break; }
        }
        return out;
    }

    /**
     * Ask a browser that has just started what it says of itself. Its name
     * it gives when asked. Its make it tells only a site it trusts, so a
     * page is sent to an https address that does not exist, and the request
     * is read and refused before anything is sent.
     */
    private static Identity identity(Running r) {
        Map<String, String> hints = Map.of();
        String target = null;
        boolean asked = false;
        try {
            target = text(ask(r, null, "Target.createTarget", "{\"url\":\"about:blank\"}", 10_000).get("targetId"));
            String session = text(ask(r, null, "Target.attachToTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\",\"flatten\":true}", 10_000).get("sessionId"));
            if (session != null) {
                r.asking = session;
                ask(r, session, "Fetch.enable", EVERY_REQUEST, 10_000);
                tell(r, session, "Page.navigate", "{\"url\":\"https://browser.invalid/\"}");
                JsonValue req = r.told.get(10, TimeUnit.SECONDS).get("request");
                JsonValue hs = req == null ? null : req.get("headers");
                Map<String, String> sent = new java.util.LinkedHashMap<>();
                if (hs != null && hs.isObject()) for (String k : hs.keys()) sent.put(k, text(hs.get(k)));
                hints = hints(sent);
                asked = true;
            }
        } catch (Exception e) {
            Debug.log("render browser did not say what it is: " + e);
        } finally {
            r.asking = null;
            if (target != null) tell(r, null, "Target.closeTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\"}");
        }
        return new Identity(withWindow(r.reported), hints, asked);
    }

    private static Running launched(String binary, Settings settings, String with, boolean noSandbox, String userAgent) throws Unavailable {
        Running r = new Running();
        r.startedWith = with;
        STARTED.add(r);
        try {
            r.sink = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread closer = new Thread(() -> refuseAll(r.sink), "opensuite-render-sink");
            closer.setDaemon(true);
            closer.start();
            r.profile = Files.createTempDirectory("opensuite-render");
            r.said = File.createTempFile("opensuite-render", ".log");
            r.said.deleteOnExit();
            List<String> cmd = command(binary, r.profile, r.sink.getLocalPort(), settings, userAgent);
            if (!viaSocket && !Os.WINDOWS) {
                // Where there are pipes the browser is given no port: any program on the machine could connect to one.
                if (new File("/bin/sh").canExecute()) startOnPipes(r, cmd);
                if (r.wire == null) throw new IOException("no pipes to control the browser over");
            } else {
                startOnSocket(r, cmd);
            }
            // The suite began to exit while the browser was coming up: it is not left running.
            if (r.cleared.get() || exiting) {
                r.process.destroyForcibly();
                try { r.process.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                cleared(r);
                throw new IOException("the suite is closing");
            }
            Thread reader = new Thread(() -> read(r), "opensuite-render");
            reader.setDaemon(true);
            reader.start();
            // The first answer shows the browser is up and listening.
            JsonValue version = ask(r, null, "Browser.getVersion", "{}", 20_000);
            r.reported = version == null ? null : text(version.get("userAgent"));
            if (spends) spend(r);
            // A window a page opens is heard of here, and closed.
            ask(r, null, "Target.setDiscoverTargets", "{\"discover\":true}");
        } catch (Exception e) {
            String text = "";
            try { if (r.said != null) text = Files.readString(r.said.toPath(), StandardCharsets.ISO_8859_1); } catch (IOException ignored) { }
            close(r);
            boolean sandbox = EmbeddedBrowser.refusesSandbox(text) || text.contains("--no-sandbox");
            Debug.log("render browser did not start: " + e + (text.isBlank() ? "" : "\n" + text.strip()));
            if (e instanceof Unspent) {
                SILENT.put(binary, System.currentTimeMillis());
                throw new Unavailable(UNSPENT, false);
            }
            throw new Unavailable(sandbox ? "The system does not permit the browser's sandbox." : "The browser could not be started.", sandbox);
        }
        return r;
    }

    /** The browser's command line: no window, a profile of its own, and no way out but through this process. */
    static List<String> command(String binary, Path profile, int sinkPort, Settings settings, String userAgent) {
        List<String> cmd = new ArrayList<>();
        cmd.add(binary);
        cmd.add("--headless=new");
        cmd.add("--user-data-dir=" + profile);
        // Whatever is not stopped and answered here (a WebSocket, a worker's request) goes to a port that closes it.
        cmd.add("--proxy-server=http://127.0.0.1:" + sinkPort);
        cmd.add("--proxy-bypass-list=<-loopback>");
        cmd.add("--host-resolver-rules=MAP * ~NOTFOUND");
        // A page's WebRTC is given no address to send from: nothing leaves but through the proxy, which closes it.
        // The first is the browser's own name for it, the second the name its older, windowless mode knows.
        cmd.add("--webrtc-ip-handling-policy=disable_non_proxied_udp");
        cmd.add("--force-webrtc-ip-handling-policy=disable_non_proxied_udp");
        cmd.add("--disable-quic");
        cmd.add("--no-pings");
        cmd.add("--no-first-run");
        cmd.add("--no-default-browser-check");
        cmd.add("--disable-background-networking");
        cmd.add("--disable-sync");
        cmd.add("--disable-component-update");
        cmd.add("--disable-default-apps");
        cmd.add("--disable-extensions");
        cmd.add("--disable-breakpad");
        cmd.add("--disable-domain-reliability");
        cmd.add("--disable-client-side-phishing-detection");
        cmd.add("--metrics-recording-only");
        cmd.add("--disk-cache-size=1");
        cmd.add("--mute-audio");
        cmd.add("--hide-scrollbars");
        // A page may open a window as it would in a browser. It is closed at once, and nothing is loaded in it.
        cmd.add("--disable-popup-blocking");
        // The picture's colours are the page's own, whatever display the browser thinks it has.
        cmd.add("--force-color-profile=srgb");
        // No window of its own: a page is opened for each response and closed after it.
        cmd.add("--no-startup-window");
        // With no window on a screen the browser may count a page as covered, stop drawing it and slow its scripts.
        // A page here is always one being looked at: it is drawn, and runs, as one in front would be.
        cmd.add("--disable-backgrounding-occluded-windows");
        cmd.add("--disable-renderer-backgrounding");
        List<String> off = new ArrayList<>(BrowserFlags.navigationFeatures());
        // A renderer kept ready for the next page would stand idle between one response and the next.
        off.addAll(List.of("SpareRendererForSitePerProcess", "MediaRouter", "DialMediaRouteProvider", "OptimizationHints",
                "AutofillServerCommunication", "CertificateTransparencyComponentUpdater",
                // With this a page's WebRTC has the browser join the local network's name service to hide its address.
                "WebRtcHideLocalIpsWithMdns"));
        cmd.add("--disable-features=" + String.join(",", off));
        if (settings != null) {
            if (settings.getBool(BrowserFlags.NO_SANDBOX, false)) cmd.add("--no-sandbox");
            if (!settings.getBool(BrowserFlags.GPU, true)) cmd.add("--disable-gpu");
        }
        if (Os.MAC) cmd.add("--use-mock-keychain");
        // A page is shown as a browser with a window would be sent it, and its scripts are told the same.
        if (userAgent != null && plain(userAgent) && !userAgent.isBlank()) cmd.add("--user-agent=" + userAgent);
        return cmd;
    }

    private static void refuseAll(ServerSocket sink) {
        while (!sink.isClosed()) {
            // Whatever the browser tries to send on its own account is closed unanswered.
            try (Socket s = sink.accept()) { }
            catch (IOException e) { return; }
        }
    }

    /** The longest message taken from the browser. A longer one (a page can have it send its request's whole body) is let by unread. */
    static final int MAX_MESSAGE = maxMessage(Runtime.getRuntime().maxMemory());

    /** A message is held several times over as it is read: no more than a thirty-second of the memory there is, a picture's worth at least. */
    static int maxMessage(long memory) {
        return (int) Math.min(128L << 20, Math.max(32L << 20, memory / 32));
    }

    /**
     * The browser's messages out of the bytes of its pipe: each ends with a
     * zero byte, and what follows one in the same read is the start of the
     * next. Each byte is looked at once.
     */
    static final class Messages {
        private final int most;
        private byte[] held = new byte[1 << 16];
        private int length, looked;
        /** Set while a message too long to take is going by. */
        private boolean passing;
        Messages(int most) { this.most = most; }

        void add(byte[] bytes, int n) {
            int from = 0;
            if (passing) {
                while (from < n && bytes[from] != 0) from++;
                if (from == n) return;
                passing = false;
                from++;
            }
            if (length + n - from > held.length) held = java.util.Arrays.copyOf(held, Math.max(length + n - from, (int) Math.min(Integer.MAX_VALUE - 16, held.length * 2L)));
            System.arraycopy(bytes, from, held, length, n - from);
            length += n - from;
        }

        /** The next whole message, or null when more bytes are needed. */
        String next() {
            for (; looked < length; looked++) {
                if (held[looked] != 0) continue;
                // One that ended just past the limit is let by like any other that is too long.
                String whole = looked > most ? null : new String(held, 0, looked, StandardCharsets.UTF_8);
                System.arraycopy(held, looked + 1, held, 0, length - looked - 1);
                length -= looked + 1;
                looked = -1;
                if (held.length > (1 << 20) && length < (1 << 16)) held = java.util.Arrays.copyOf(held, 1 << 16);
                if (whole == null) continue;
                looked = 0;
                return whole;
            }
            if (length > most) {
                passing = true;
                length = 0;
                looked = 0;
                held = new byte[1 << 16];
            }
            return null;
        }
    }

    /**
     * What the browser keeps of a crash is of a page that was being tested. Left alone it goes under the user's
     * own folder for the browser, whatever profile was named, so it is sent to the profile, and deleted with it.
     */
    static ProcessBuilder surrounded(ProcessBuilder pb, Path profile) {
        pb.environment().put("BREAKPAD_DUMP_LOCATION", profile.resolve("crashes").toString());
        String first = programsFirst;
        if (first != null) pb.environment().merge("PATH", first, (was, add) -> add + File.pathSeparator + was);
        return pb;
    }

    private static void startOnPipes(Running r, List<String> cmd) throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("opensuite-render-pipe");
        File in = dir.resolve("in").toFile(), out = dir.resolve("out").toFile();
        try {
            Process mk = new ProcessBuilder("mkfifo", "-m", "600", in.getPath(), out.getPath())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (mk.waitFor() != 0) return;
            ProcessBuilder pb = new ProcessBuilder(NewTabPage.wrapped(cmd))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(r.said);
            pb.environment().put("OPENSUITE_PIPE_IN", in.getPath());
            pb.environment().put("OPENSUITE_PIPE_OUT", out.getPath());
            r.process = surrounded(pb, r.profile).start();
            // The shell opens the pipes in this order, each open waiting for its other end.
            OutputStream to = new FileOutputStream(in);
            InputStream from = new FileInputStream(out);
            r.wire = new Wire() {
                private final Messages messages = new Messages(MAX_MESSAGE);
                private final byte[] chunk = new byte[65536];
                @Override public synchronized void send(byte[]... parts) throws IOException {
                    r.writing = System.currentTimeMillis();
                    try {
                        for (byte[] part : parts) to.write(part);
                        to.write(0);
                        to.flush();
                    } finally {
                        r.writing = 0;
                    }
                }
                @Override public String next() throws IOException {
                    for (;;) {
                        String whole = messages.next();
                        if (whole != null) return whole;
                        int n = from.read(chunk);
                        if (n < 0) return null;
                        messages.add(chunk, n);
                    }
                }
                @Override public void close() {
                    try { to.close(); } catch (IOException ignored) { }
                    try { from.close(); } catch (IOException ignored) { }
                }
            };
        } finally {
            in.delete();
            out.delete();
            dir.toFile().delete();
        }
    }

    private static void startOnSocket(Running r, List<String> cmd) throws Exception {
        List<String> with = new ArrayList<>(cmd);
        with.add(1, "--remote-debugging-port=0");
        r.process = surrounded(new ProcessBuilder(with).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(r.said), r.profile).start();
        // The browser writes its port, then the path of its own socket, once it is listening.
        Path portFile = r.profile.resolve("DevToolsActivePort");
        List<String> lines = List.of();
        for (int i = 0; i < 150 && r.process.isAlive(); i++) {
            try { lines = Files.readAllLines(portFile); } catch (IOException notYet) { lines = List.of(); }
            if (lines.size() >= 2 && !lines.get(1).isBlank()) break;
            Thread.sleep(200);
        }
        if (lines.size() < 2) throw new IOException("the browser gave no debugging port");
        r.ownPort = Integer.parseInt(lines.get(0).trim());
        LinkedBlockingQueue<String> got = new LinkedBlockingQueue<>();
        final String END = new String("end");
        java.net.http.WebSocket socket = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()
                .newWebSocketBuilder()
                .buildAsync(java.net.URI.create("ws://127.0.0.1:" + r.ownPort + lines.get(1).trim()), new java.net.http.WebSocket.Listener() {
                    private StringBuilder part = new StringBuilder();
                    private boolean passing;
                    @Override public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket w, CharSequence data, boolean last) {
                        // A message too long to take is let by, as on the pipes.
                        if (!passing && (long) part.length() + data.length() > MAX_MESSAGE) { passing = true; part = new StringBuilder(); }
                        if (!passing) part.append(data);
                        if (last) {
                            if (!passing) got.add(part.toString());
                            passing = false;
                            part.setLength(0);
                        }
                        w.request(1);
                        return null;
                    }
                    @Override public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket w, int code, String reason) { got.add(END); return null; }
                    @Override public void onError(java.net.http.WebSocket w, Throwable error) { got.add(END); }
                })
                .get(10, TimeUnit.SECONDS);
        r.process.onExit().thenRun(() -> got.add(END));
        r.wire = new Wire() {
            @Override public synchronized void send(byte[]... parts) throws IOException {
                r.writing = System.currentTimeMillis();
                try { socket.sendText(new String(Bytes.concat(parts), StandardCharsets.UTF_8), true).get(Math.max(1_000, deafMs), TimeUnit.MILLISECONDS); }
                catch (Exception e) { throw new IOException(e); }
                finally { r.writing = 0; }
            }
            @Override public String next() {
                try { String m = got.take(); return m == END ? null : m; }
                catch (InterruptedException e) { return null; }
            }
            @Override public void close() { socket.abort(); }
        };
    }

    private static void close(Running r) {
        if (!r.cleared.compareAndSet(false, true)) return;
        boolean answering = !r.closed;
        r.closed = true;
        Debug.log("render browser closed");
        if (answering && r.wire != null && r.process != null && r.process.isAlive()) {
            // Asked to close, but not waited on: a browser that has stopped reading holds whoever is writing to it,
            // and is let go only when it is ended below.
            Thread asks = new Thread(() -> {
                try { r.wire.send(("{\"id\":" + r.ids.incrementAndGet() + ",\"method\":\"Browser.close\"}").getBytes(StandardCharsets.UTF_8)); }
                catch (IOException | RuntimeException ignored) { }
            }, "opensuite-render-close");
            asks.setDaemon(true);
            asks.start();
        }
        if (r.process != null) {
            try {
                if (!r.process.waitFor(2, TimeUnit.SECONDS)) { r.process.destroyForcibly(); r.process.waitFor(2, TimeUnit.SECONDS); }
            } catch (InterruptedException e) { r.process.destroyForcibly(); Thread.currentThread().interrupt(); }
        }
        cleared(r);
    }

    /** What is left of a browser that has ended is put away: its channel, its port, whoever waits on it, its folder. */
    private static void cleared(Running r) {
        if (r.wire != null) r.wire.close();
        try { if (r.sink != null) r.sink.close(); } catch (IOException ignored) { }
        for (CompletableFuture<JsonValue> f : r.asked.values()) f.completeExceptionally(new IOException("the browser closed"));
        gone(r);
        if (r.said != null) r.said.delete();
        if (r.profile != null) {
            // The browser's helpers can still be writing as it closes: the folder is gone once they are.
            File profile = r.profile.toFile();
            for (int i = 0; i < 10 && profile.exists(); i++) {
                deleteTree(profile);
                if (profile.exists()) try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        STARTED.remove(r);
    }

    /**
     * No more of a page's requests are sent. Those waiting their turn are dropped; those that are out end when their
     * connections are closed. Their threads are not interrupted: one that was writing what it fetched to the file of
     * kept responses would close that file for every page.
     */
    private static void stop(java.util.concurrent.ThreadPoolExecutor fetchers) {
        fetchers.shutdown();
        fetchers.getQueue().clear();
    }

    /** The browser is no more: whoever waits on it is answered, and each view still looking at a page of it is told. */
    private static void gone(Running r) {
        r.told.completeExceptionally(new IOException("the browser closed"));
        for (Job j : new ArrayList<>(r.contexts.values())) {
            j.loaded.completeExceptionally(new IOException("the browser closed"));
            stop(j.fetchers);
            for (HttpClient.Cancel c : j.sends) c.cancel();
            if (j.live && !exiting) FRAMES.execute(() -> j.page.lost(false));
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null && !Files.isSymbolicLink(f.toPath())) for (File k : kids) deleteTree(k);
        f.delete();
    }

    // ---- talking to it ----

    private static void read(Running r) {
        try {
            for (String msg; (msg = r.wire.next()) != null; ) {
                JsonValue m;
                try { m = JsonValue.parse(msg); } catch (RuntimeException e) { continue; }
                if (m == null || !m.isObject()) continue;
                JsonValue id = m.get("id");
                if (id != null && id.isNumber()) {
                    CompletableFuture<JsonValue> f = r.asked.remove(id.asInt());
                    if (f == null) continue;
                    JsonValue error = m.get("error");
                    if (error != null && !error.isNull()) f.completeExceptionally(new IOException(text(error.get("message"))));
                    else f.complete(m.get("result"));
                    continue;
                }
                String method = text(m.get("method"));
                if (method != null) {
                    try { event(r, method, text(m.get("sessionId")), m.get("params")); }
                    catch (RuntimeException e) { Debug.log("render browser: " + e); }
                }
            }
        } catch (IOException e) {
            // The browser closed: the channel goes with it.
        } catch (OutOfMemoryError e) {
            // A message there was no room for: the browser is closed, and started again for the next page.
            Debug.log("render browser: no memory for what it sent");
            Thread closes = new Thread(() -> close(r), "opensuite-render-close");
            closes.setDaemon(true);
            closes.start();
        } finally {
            r.closed = true;
            for (CompletableFuture<JsonValue> f : r.asked.values()) f.completeExceptionally(new IOException("the browser closed"));
            gone(r);
        }
    }

    private static JsonValue ask(Running r, String session, String method, String params, long waitMs) throws Exception {
        return ask(r, session, method, params.getBytes(StandardCharsets.UTF_8), waitMs);
    }

    private static JsonValue ask(Running r, String session, String method, byte[] params, long waitMs) throws Exception {
        int n = r.ids.incrementAndGet();
        CompletableFuture<JsonValue> f = new CompletableFuture<>();
        r.asked.put(n, f);
        try {
            tell(r, n, session, method, params);
            return f.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof Exception c ? c : e;
        } finally {
            r.asked.remove(n);
        }
    }

    private static JsonValue ask(Running r, String session, String method, String params) throws Exception {
        return ask(r, session, method, params, 15_000);
    }

    /** Say something whose answer is not waited for. */
    private static void tell(Running r, String session, String method, String params) {
        try { tell(r, r.ids.incrementAndGet(), session, method, params); }
        catch (IOException e) { /* the browser closed; the reader sees it too */ }
    }

    private static void tell(Running r, int id, String session, String method, String params) throws IOException {
        tell(r, id, session, method, params.getBytes(StandardCharsets.UTF_8));
    }

    private static final byte[] CLOSING = { '}' };

    /** The parameters go out as they are, beside the rest of the message: a large answer is not copied to be sent. */
    private static void tell(Running r, int id, String session, String method, byte[] params) throws IOException {
        if (r.closed) throw new IOException("the browser closed");
        r.wire.send(("{\"id\":" + id + (session == null ? "" : ",\"sessionId\":\"" + Cdp.jsonEscape(session) + "\"")
                + ",\"method\":\"" + method + "\",\"params\":").getBytes(StandardCharsets.UTF_8), params, CLOSING);
    }

    private static String text(JsonValue v) { return v != null && v.isString() ? v.asString() : null; }

    private static final String EVERY_REQUEST = "{\"patterns\":[{\"urlPattern\":\"*\"}]}";
    private static final String WITH_WORKERS = "{\"autoAttach\":true,\"waitForDebuggerOnStart\":true,\"flatten\":true}";

    private static void event(Running r, String method, String session, JsonValue params) {
        if (params == null) return;
        if (session == null) {
            if (method.equals("Target.targetCreated")) opened(r, params.get("targetInfo"));
            return;
        }
        if (session.equals(r.spending)) {
            // The browser says in the page's log what became of the address it was sent to.
            // Only its refusal of that address for want of a click counts: anything else in the log is not its answer.
            JsonValue entry = method.equals("Log.entryAdded") ? params.get("entry") : null;
            if (entry != null && refusedUnasked(text(entry.get("text")))) r.spent.complete(params);
            return;
        }
        if (session.equals(r.asking)) {
            if (method.equals("Fetch.requestPaused")) {
                r.told.complete(params);
                String id = text(params.get("requestId"));
                if (id != null) tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"BlockedByClient\"}");
            }
            return;
        }
        Job j = r.jobs.get(session);
        if (j == null) return;
        boolean page = session.equals(j.session);
        switch (method) {
            case "Fetch.requestPaused" -> paused(r, j, session, params);
            case "Page.loadEventFired" -> { if (page) j.loaded.complete(null); }
            // A script's alert would hold the page still until answered.
            case "Page.javascriptDialogOpening" -> tell(r, session, "Page.handleJavaScriptDialog", "{\"accept\":false}");
            case "Page.screencastFrame" -> { if (page) frame(r, j, params); }
            case "Target.attachedToTarget" -> attached(r, j, params);
            case "Target.detachedFromTarget" -> {
                String child = text(params.get("sessionId"));
                if (child != null && !child.equals(j.session)) r.jobs.remove(child);
            }
            case "Inspector.targetCrashed" -> {
                if (page) {
                    j.loaded.completeExceptionally(new IOException("the page crashed the browser's renderer"));
                    if (j.live) FRAMES.execute(() -> j.page.lost(true));
                }
            }
            default -> { }
        }
    }

    /** A worker of the page's has started, and waits: what it asks for is stopped here as the page's is, and then it runs. */
    private static void attached(Running r, Job j, JsonValue p) {
        String child = text(p.get("sessionId"));
        if (child == null || j.done) return;
        r.jobs.put(child, j);
        tell(r, child, "Fetch.enable", EVERY_REQUEST);
        tell(r, child, "Target.setAutoAttach", WITH_WORKERS);
        tell(r, child, "Runtime.runIfWaitingForDebugger", "{}");
    }

    /** Something new is open in the browser. A window a page opened for itself is closed: the view shows the response and nothing else. */
    private static void opened(Running r, JsonValue info) {
        if (info == null || !"page".equals(text(info.get("type")))) return;
        String context = text(info.get("browserContextId")), target = text(info.get("targetId"));
        Job j = context == null ? null : r.contexts.get(context);
        if (j == null || target == null || target.equals(j.target)) return;
        tell(r, null, "Target.closeTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\"}");
    }

    /** The browser's picture of a page that has changed. It sends the next once this one is acknowledged. */
    private static void frame(Running r, Job j, JsonValue p) {
        String data = text(p.get("data"));
        JsonValue number = p.get("sessionId");
        if (data == null || number == null || !number.isNumber()) return;
        int ack = number.asInt();
        j.latest = data;
        long wait = Math.max(0, j.frameAt + FRAME_MS - System.currentTimeMillis());
        FRAMES.schedule(() -> {
            j.frameAt = System.currentTimeMillis();
            if (j.done || r.closed) return;
            hand(j, data);
            tell(r, j.session, "Page.screencastFrameAck", "{\"sessionId\":" + ack + "}");
        }, wait, TimeUnit.MILLISECONDS);
    }

    /** A later picture of a page is given to the view looking at it, once. Only the thread that paces the pictures calls this. */
    private static void hand(Job j, String data) {
        Consumer<Shot> watcher = j.page.watcher;
        if (!j.live || watcher == null || j.page.cancelled() || data == j.handed) return;
        j.handed = data;
        try {
            BufferedImage image = picture(data);
            if (image != null) watcher.accept(new Shot(image, image.getWidth() / (double) j.page.width));
        } catch (RuntimeException e) { Debug.log("render view: " + e); }
    }

    private static BufferedImage picture(String data) {
        if (data == null) return null;
        // Read from memory: left to itself the reader writes each picture to a file first.
        // The reader closes what it is given once the picture is read.
        try { return javax.imageio.ImageIO.read(new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(data)))); }
        catch (IOException | IllegalArgumentException e) { return null; }
    }

    /** A request of the page's or of a worker of it, stopped before it was sent: answer it or refuse it. */
    private static void paused(Running r, Job j, String session, JsonValue p) {
        String id = text(p.get("requestId"));
        JsonValue req = p.get("request");
        if (id == null || req == null) return;
        String url = text(req.get("url")), type = text(p.get("resourceType"));
        String method = text(req.get("method"));
        j.lastActivity = System.currentTimeMillis();
        // What it would be with additional requests allowed: whether they are is asked below.
        Verdict v = verdict(url, type, j.first.compareAndSet(true, false), true, r.ownPort);
        JsonValue sent = req.get("headers");
        if (v == Verdict.FETCH && sent != null && sent.isObject() && unwanted(type, text(sent.get("Accept")), text(sent.get("Service-Worker")))) v = Verdict.REFUSE;
        if (v == Verdict.STORED) {
            j.inFlight.incrementAndGet();
            ANSWERS.execute(() -> {
                try { fulfil(r, session, id, j.page.response, true); }
                finally { settled(j); }
            });
            return;
        }
        if (v == Verdict.STAY) {
            tell(r, session, "Fetch.fulfillRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"responseCode\":204,\"responseHeaders\":[]}");
            return;
        }
        // Only a GET is ever made for a page, and it is the suite's own: a request of another kind is not sent.
        if (v == Verdict.FETCH && method != null && !method.equals("GET")) v = Verdict.REFUSE;
        // What was fetched for a page before is not fetched again, and is all there is with additional requests off.
        Kept had = v == Verdict.FETCH ? listed(url) : null;
        if (had != null && had.tooLarge()) {
            tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            return;
        }
        if (had != null) {
            j.inFlight.incrementAndGet();
            // Read back from the file, if that is where it is, away from the thread that hears the browser.
            ANSWERS.execute(() -> {
                try {
                    HttpMessage response = j.done || r.closed ? null : had.response();
                    if (response != null) fulfil(r, session, id, response, false);
                    else tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
                } catch (Throwable e) {
                    tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
                } finally { settled(j); }
            });
            return;
        }
        if (v == Verdict.REFUSE || !j.page.fetch) {
            tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"BlockedByClient\"}");
            return;
        }
        j.requests.incrementAndGet();
        j.inFlight.incrementAndGet();
        Runnable fetch = () -> {
            HttpClient.Cancel mine = new HttpClient.Cancel();
            try {
                // A page that is let go ends the requests it has out; one let go just now is seen here.
                j.sends.add(mine);
                if (j.done || r.closed) return;
                HttpMessage got = fetched(url, r.userAgent, r.hints, r.ownPort, mine);
                if (j.done || r.closed) return;
                if (got != null) fulfil(r, session, id, got, false);
                else tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            } catch (Throwable e) {
                // Whatever went wrong, the page is not left waiting for an answer.
                tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            } finally {
                j.sends.remove(mine);
                settled(j);
            }
        };
        try {
            j.fetchers.execute(fetch);
        } catch (java.util.concurrent.RejectedExecutionException full) {
            // More waiting than a page is allowed, or the page has been let go.
            settled(j);
            tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
        }
    }

    private static void settled(Job j) {
        j.inFlight.decrementAndGet();
        j.lastActivity = System.currentTimeMillis();
    }

    private static void fulfil(Running r, String session, String id, HttpMessage response, boolean page) {
        int room = 0;
        try {
            // Only so much is on its way to the browser at once: counted as it is written out, three times its size.
            // One that is packed is counted as the most it may unpack to until it has been, so that one unpacks at a time.
            String how = response.header("Content-Encoding");
            room = megabytes(how == null || asSent(how) ? response.body().length : maxFetched());
            HANDING.acquireUninterruptibly(room);
            HttpMessage whole = unpacked(response);
            int needs = megabytes(whole.body().length);
            if (needs < room) { HANDING.release(room - needs); room = needs; }
            try {
                ask(r, session, "Fetch.fulfillRequest", answerOf(id, whole, page), 15_000);
            } catch (Exception e) {
                // A header the browser will not take: the page is still shown, as plain a response as can be.
                if (!page || r.closed) throw e;
                String type = whole.header("Content-Type");
                HttpMessage bare = new HttpMessage(Bytes.concat(
                        ("HTTP/1.1 200 OK\r\n" + (type != null && plain(type) ? "Content-Type: " + type + "\r\n" : "") + "\r\n").getBytes(StandardCharsets.ISO_8859_1),
                        whole.body()));
                tell(r, r.ids.incrementAndGet(), session, "Fetch.fulfillRequest", answerOf(id, bare, true));
            }
        } catch (Throwable e) {
            // Too large to hand over, packed in a way not undone here, or the browser would not take it:
            // the request fails, and the page is not left waiting.
            tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
        } finally {
            if (room > 0) HANDING.release(room);
        }
    }

    private static int megabytes(int bytes) { return Math.min(HAND_MB, 3 * (1 + (bytes >> 20))); }

    private static Shot draw(Running r, Page page) throws Exception {
        Job j = new Job(page);
        j.context = text(ask(r, null, "Target.createBrowserContext", "{\"disposeOnDetach\":true}").get("browserContextId"));
        if (j.context == null) throw new IOException("the browser gave no context for the page");
        String ctx = Cdp.jsonEscape(j.context);
        boolean watched = false;
        try {
            // Nothing the page offers is saved to this computer.
            ask(r, null, "Browser.setDownloadBehavior", "{\"behavior\":\"deny\",\"browserContextId\":\"" + ctx + "\"}");
            j.target = text(ask(r, null, "Target.createTarget", "{\"url\":\"about:blank\",\"browserContextId\":\"" + ctx
                    + "\",\"width\":" + page.width + ",\"height\":" + HEIGHT + "}").get("targetId"));
            j.session = text(ask(r, null, "Target.attachToTarget", "{\"targetId\":\"" + Cdp.jsonEscape(j.target) + "\",\"flatten\":true}").get("sessionId"));
            if (j.session == null) throw new IOException("the browser gave no session for the page");
            r.jobs.put(j.session, j);
            r.contexts.put(j.context, j);
            ask(r, j.session, "Page.enable", "{}");
            // Every request, of every kind, stops here before it is sent; a worker's too, which waits until that is so.
            ask(r, j.session, "Fetch.enable", EVERY_REQUEST);
            ask(r, j.session, "Target.setAutoAttach", WITH_WORKERS);
            ask(r, j.session, "Emulation.setDeviceMetricsOverride", "{\"width\":" + page.width + ",\"height\":" + HEIGHT
                    + ",\"deviceScaleFactor\":" + page.scale + ",\"mobile\":false}");
            // The browser says so each time what the page shows has changed.
            ask(r, j.session, "Page.startScreencast", "{\"format\":\"png\"}");
            JsonValue went = ask(r, j.session, "Page.navigate", "{\"url\":\"" + Cdp.jsonEscape(page.url) + "\"}", loadMs);
            String failed = went == null ? null : text(went.get("errorText"));
            // A response the browser would save rather than show, or an address it will not open.
            if (failed != null && !failed.isEmpty()) throw new Unavailable("The browser does not show this response.", false, true);
            long began = System.currentTimeMillis();
            try { CompletableFuture.anyOf(j.loaded, page.stop).get(loadMs, TimeUnit.MILLISECONDS); }
            catch (java.util.concurrent.TimeoutException slow) { /* drawn as far as it has got */ }
            catch (java.util.concurrent.ExecutionException e) { throw e.getCause() instanceof Exception c ? c : e; }
            // What a script asks for once the page has loaded is waited for, briefly.
            long settle = page.watcher == null ? settleMs : Math.min(settleMs, WATCHED_SETTLE_MS);
            long until = Math.min(System.currentTimeMillis() + settle, began + loadMs + settle);
            while (!page.cancelled() && System.currentTimeMillis() < until
                    && (j.inFlight.get() > 0 || System.currentTimeMillis() - j.lastActivity < QUIET_MS)) Thread.sleep(40);
            if (page.cancelled()) throw new Unavailable("Another page was asked for.", false, true);
            BufferedImage image = null;
            String before = j.latest;
            try {
                JsonValue shot = ask(r, j.session, "Page.captureScreenshot", "{\"format\":\"png\"}", 5_000);
                image = picture(shot == null ? null : text(shot.get("data")));
            } catch (java.util.concurrent.TimeoutException busy) {
                // A script that never yields: the page is shown as it last was, or as nothing if it never was.
                image = picture(j.latest);
            }
            if (image == null) {
                image = new BufferedImage((int) Math.round(page.width * page.scale), (int) Math.round(HEIGHT * page.scale), BufferedImage.TYPE_INT_RGB);
                java.awt.Graphics2D g = image.createGraphics();
                g.setColor(java.awt.Color.WHITE);
                g.fillRect(0, 0, image.getWidth(), image.getHeight());
                g.dispose();
            }
            if (Debug.enabled()) Debug.log("rendered " + page.url + " in " + (System.currentTimeMillis() - began) + " ms, " + image.getWidth() + "x" + image.getHeight()
                    + ", additional requests " + (page.fetch ? "on (" + j.requests.get() + " fetched)" : "off"));
            Shot shot = new Shot(image, image.getWidth() / (double) page.width);
            if (page.watcher != null) {
                // The page stays as it is, and its later pictures are handed on, until the view lets go of it.
                watched = true;
                j.live = true;
                // What the browser drew while the first picture was being taken came before anyone was looking, and may show
                // more than that picture does: it is handed on now, or the view would wait for the page's next change to see it.
                String since = j.latest;
                if (since != before) FRAMES.execute(() -> hand(j, since));
                page.stop.thenRunAsync(() -> end(r, j), FRAMES);
                // The browser may have gone between the picture and now: the view is told, as it would have been.
                if (r.closed && !exiting) FRAMES.execute(() -> page.lost(false));
            }
            return shot;
        } finally {
            if (!watched) end(r, j);
        }
    }

    /** Let go of a page: it, its scripts, its workers, its cookies and anything it opened go with its context. */
    private static void end(Running r, Job j) {
        if (!j.ended.compareAndSet(false, true)) return;
        j.done = true;
        r.jobs.values().removeIf(other -> other == j);
        r.contexts.values().removeIf(other -> other == j);
        stop(j.fetchers);
        for (HttpClient.Cancel c : j.sends) c.cancel();
        if (!r.closed && j.context != null) tell(r, null, "Target.disposeBrowserContext", "{\"browserContextId\":\"" + Cdp.jsonEscape(j.context) + "\"}");
        lastUsed = System.currentTimeMillis();
    }
}
