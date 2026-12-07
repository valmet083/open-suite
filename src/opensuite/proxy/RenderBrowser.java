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
import java.io.ByteArrayOutputStream;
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
 * refused.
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

    // ---- what has been fetched before ----

    /** The most that is kept of what pages had fetched, and the most of it one response may be. */
    static final long KEEP_BYTES = 64L << 20;
    static final int KEEP_ONE = 8 << 20;
    /** What was fetched for a page, by address, least lately used first. */
    private static final java.util.LinkedHashMap<String, HttpMessage> KEPT = new java.util.LinkedHashMap<>(64, 0.75f, true);
    private static long keptBytes;

    /** Keep what an address answered, for the next page that names it. */
    static void keep(String url, HttpMessage response) {
        if (url == null || response == null || response.length() > KEEP_ONE) return;
        synchronized (KEPT) {
            HttpMessage was = KEPT.put(url, response);
            keptBytes += response.length() - (was == null ? 0 : was.length());
            for (java.util.Iterator<HttpMessage> it = KEPT.values().iterator(); keptBytes > KEEP_BYTES && it.hasNext(); ) {
                keptBytes -= it.next().length();
                it.remove();
            }
        }
    }

    /** What an address answered when it was last fetched for a page, or null. */
    static HttpMessage kept(String url) {
        synchronized (KEPT) { return url == null ? null : KEPT.get(url); }
    }

    /** Forget everything that was fetched for pages. */
    public static void forget() {
        synchronized (KEPT) { KEPT.clear(); keptBytes = 0; }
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
        if (ownPort > 0 && a.port == ownPort && a.loopback()) { refusedOwnPort.incrementAndGet(); return Verdict.REFUSE; }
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

        boolean loopback() {
            String h = host.toLowerCase(Locale.ROOT);
            return h.equals("localhost") || h.endsWith(".localhost") || h.startsWith("127.") || h.equals("[::1]") || h.equals("0.0.0.0");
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
        HttpMessage m = response.copy();
        HttpClient.unpack(m);
        int status = m.statusCode();
        if (page || status < 100 || status > 599) status = 200;
        StringBuilder b = new StringBuilder(m.length() * 4 / 3 + 512);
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
        b.append("],\"body\":\"").append(Base64.getEncoder().encodeToString(m.body())).append("\"}");
        return b.toString();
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

    /** How many times one request of a page is sent on before it is given up. */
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
        try { return new java.net.URI(at).resolve(to).toString(); }
        catch (Exception e) { return to; }
    }

    /**
     * Fetch an address for a page, following where it is sent on. The suite
     * follows, not the browser, so the page gets the last response at the
     * address it asked for. Each address on the way is asked about as the
     * first was, and only the last response is kept, at its own address.
     * Null when nothing came of it.
     */
    static HttpMessage fetched(String url, String userAgent, Map<String, String> hints, int ownPort) {
        String at = url;
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            if (hop > 0 && verdict(at, "Other", false, true, ownPort) != Verdict.FETCH) return null;
            Address a = Address.parse(at);
            if (a == null) return null;
            HttpClient.Options opt = new HttpClient.Options();
            // A picture is not waited on for as long as a request the tester sent; 0 in the settings is no limit at all.
            opt.connectTimeoutMs = opt.connectTimeoutMs <= 0 ? 10_000 : Math.min(opt.connectTimeoutMs, 10_000);
            opt.readTimeoutMs = opt.readTimeoutMs <= 0 ? 15_000 : Math.min(opt.readTimeoutMs, 15_000);
            opt.followRedirects = false;   // followed here, so that each address is asked about
            HttpClient.Result got = new HttpClient().send(a.service(), request(a, userAgent, hints), opt);
            if (!got.ok()) return null;
            String next = moved(at, got.response);
            if (next == null) {
                // What an address answered first is what it is kept as.
                if (hop == 0 || kept(at) == null) keep(at, got.response);
                return got.response;
            }
            at = next;
        }
        return null;
    }

    // ---- the browser ----

    /** The messages to and from the browser, one whole message at a time. */
    private interface Wire {
        void send(String json) throws IOException;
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
        final AtomicInteger ids = new AtomicInteger();
        final Map<Integer, CompletableFuture<JsonValue>> asked = new ConcurrentHashMap<>();
        /** The pages open now, by each session that speaks for one (its own, and its workers') and by browsing context. */
        final Map<String, Job> jobs = new ConcurrentHashMap<>(), contexts = new ConcurrentHashMap<>();
        /** Set once the browser no longer answers: by its closing, or by this side closing it. */
        volatile boolean closed;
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
        volatile long frameAt;
        Job(Page page) { this.page = page; }
    }

    private static volatile Running running;
    private static volatile long lastUsed;
    private static final Object LOCK = new Object();
    private static final ExecutorService FETCHERS = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "opensuite-render-fetch");
        t.setDaemon(true);
        return t;
    });
    private static final java.util.concurrent.ScheduledExecutorService IDLE = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "opensuite-render-idle");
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
        Runtime.getRuntime().addShutdownHook(new Thread(RenderBrowser::shutdown, "opensuite-render-exit"));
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
                close(r);
                running = null;
                Debug.log("render browser: " + e);
                throw new Unavailable("The browser stopped answering.", false);
            } finally {
                lastUsed = System.currentTimeMillis();
            }
        }
    }

    /** Close the browser, if one is open. It is started again when next needed. */
    public static void shutdown() {
        // Not behind the lock a page being drawn holds: the suite does not wait for a page as it exits.
        Running r = running;
        if (r != null) close(r);
    }

    static void closeIfIdle() {
        // A page being drawn holds the lock, and sets the time of last use as it ends.
        synchronized (LOCK) {
            // A page a view is still looking at keeps the browser open.
            if (running != null && running.contexts.isEmpty() && System.currentTimeMillis() - lastUsed >= idleMs) { close(running); running = null; }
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
        boolean noSandbox = settings != null && settings.getBool(BrowserFlags.NO_SANDBOX, false);
        String with = noSandbox + "|" + (settings == null || settings.getBool(BrowserFlags.GPU, true)) + "|" + viaSocket;
        if (running != null && !running.closed && running.process.isAlive() && with.equals(running.startedWith)) return running;
        if (running != null) { close(running); running = null; }
        String binary = EmbeddedBrowser.findBinary();
        if (binary == null) throw new Unavailable(EmbeddedBrowser.NO_BROWSER, false);
        if (!noSandbox && !EmbeddedBrowser.sandboxWorks()) throw new Unavailable("The system does not permit the browser's sandbox.", true);
        // What the browser calls itself is given to it as it starts, so the first time it is started twice:
        // once to ask, and again without the word that says it has no window.
        Identity who = KNOWN.get(binary);
        Running r = launched(binary, settings, with, noSandbox, who == null ? null : who.userAgent);
        if (who == null) {
            who = identity(r);
            KNOWN.put(binary, who);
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
        Identity(String userAgent, Map<String, String> hints) { this.userAgent = userAgent; this.hints = hints; }
    }

    private static final Map<String, Identity> KNOWN = new ConcurrentHashMap<>();
    private static final String[] HINTS = { "Sec-Ch-Ua", "Sec-Ch-Ua-Mobile", "Sec-Ch-Ua-Platform" };

    /** The name a browser gave, as a browser with a window would give it. */
    static String withWindow(String agent) {
        return agent == null || !plain(agent) ? null : agent.replace("HeadlessChrome/", "Chrome/");
    }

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
            }
        } catch (Exception e) {
            Debug.log("render browser did not say what it is: " + e);
        } finally {
            r.asking = null;
            if (target != null) tell(r, null, "Target.closeTarget", "{\"targetId\":\"" + Cdp.jsonEscape(target) + "\"}");
        }
        return new Identity(withWindow(r.reported), hints);
    }

    private static Running launched(String binary, Settings settings, String with, boolean noSandbox, String userAgent) throws Unavailable {
        Running r = new Running();
        r.startedWith = with;
        try {
            r.sink = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread closer = new Thread(() -> refuseAll(r.sink), "opensuite-render-sink");
            closer.setDaemon(true);
            closer.start();
            r.profile = Files.createTempDirectory("opensuite-render");
            r.said = File.createTempFile("opensuite-render", ".log");
            r.said.deleteOnExit();
            List<String> cmd = command(binary, r.profile, r.sink.getLocalPort(), settings, userAgent);
            if (!viaSocket && new File("/bin/sh").canExecute()) startOnPipes(r, cmd);
            if (r.wire == null) startOnSocket(r, cmd);
            Thread reader = new Thread(() -> read(r), "opensuite-render");
            reader.setDaemon(true);
            reader.start();
            // The first answer shows the browser is up and listening.
            JsonValue version = ask(r, null, "Browser.getVersion", "{}", 20_000);
            r.reported = version == null ? null : text(version.get("userAgent"));
            // A window a page opens is heard of here, and closed.
            ask(r, null, "Target.setDiscoverTargets", "{\"discover\":true}");
        } catch (Exception e) {
            String text = "";
            try { if (r.said != null) text = Files.readString(r.said.toPath(), StandardCharsets.ISO_8859_1); } catch (IOException ignored) { }
            close(r);
            boolean sandbox = EmbeddedBrowser.refusesSandbox(text) || text.contains("--no-sandbox");
            Debug.log("render browser did not start: " + e + (text.isBlank() ? "" : "\n" + text.strip()));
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
        List<String> off = new ArrayList<>(BrowserFlags.navigationFeatures());
        // A renderer kept ready for the next page would stand idle between one response and the next.
        off.addAll(List.of("SpareRendererForSitePerProcess", "MediaRouter", "DialMediaRouteProvider", "OptimizationHints",
                "AutofillServerCommunication", "CertificateTransparencyComponentUpdater"));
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
            r.process = pb.start();
            // The shell opens the pipes in this order, each open waiting for its other end.
            OutputStream to = new FileOutputStream(in);
            InputStream from = new FileInputStream(out);
            r.wire = new Wire() {
                private final ByteArrayOutputStream buf = new ByteArrayOutputStream();
                @Override public synchronized void send(String json) throws IOException {
                    to.write(json.getBytes(StandardCharsets.UTF_8));
                    to.write(0);
                    to.flush();
                }
                @Override public String next() throws IOException {
                    byte[] chunk = new byte[65536];
                    for (;;) {
                        // A message ends with a zero byte; what follows it in the same read is the next one's start.
                        byte[] have = buf.toByteArray();
                        for (int i = 0; i < have.length; i++) {
                            if (have[i] != 0) continue;
                            buf.reset();
                            buf.write(have, i + 1, have.length - i - 1);
                            return new String(have, 0, i, StandardCharsets.UTF_8);
                        }
                        int n = from.read(chunk);
                        if (n < 0) return null;
                        buf.write(chunk, 0, n);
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
        r.process = new ProcessBuilder(with).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(r.said).start();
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
                    private final StringBuilder part = new StringBuilder();
                    @Override public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket w, CharSequence data, boolean last) {
                        part.append(data);
                        if (last) { got.add(part.toString()); part.setLength(0); }
                        w.request(1);
                        return null;
                    }
                    @Override public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket w, int code, String reason) { got.add(END); return null; }
                    @Override public void onError(java.net.http.WebSocket w, Throwable error) { got.add(END); }
                })
                .get(10, TimeUnit.SECONDS);
        r.process.onExit().thenRun(() -> got.add(END));
        r.wire = new Wire() {
            @Override public synchronized void send(String json) throws IOException {
                try { socket.sendText(json, true).get(30, TimeUnit.SECONDS); }
                catch (Exception e) { throw new IOException(e); }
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
        try { if (answering && r.wire != null && r.process != null && r.process.isAlive()) r.wire.send("{\"id\":" + r.ids.incrementAndGet() + ",\"method\":\"Browser.close\"}"); }
        catch (IOException ignored) { }
        if (r.process != null) {
            try { if (!r.process.waitFor(2, TimeUnit.SECONDS)) r.process.destroyForcibly(); }
            catch (InterruptedException e) { r.process.destroyForcibly(); Thread.currentThread().interrupt(); }
        }
        if (r.wire != null) r.wire.close();
        try { if (r.sink != null) r.sink.close(); } catch (IOException ignored) { }
        for (CompletableFuture<JsonValue> f : r.asked.values()) f.completeExceptionally(new IOException("the browser closed"));
        if (r.said != null) r.said.delete();
        if (r.profile != null) {
            // The browser's helpers can still be writing as it closes: the folder is gone once they are.
            File profile = r.profile.toFile();
            for (int i = 0; i < 10 && profile.exists(); i++) {
                deleteTree(profile);
                if (profile.exists()) try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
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
        } finally {
            r.closed = true;
            for (CompletableFuture<JsonValue> f : r.asked.values()) f.completeExceptionally(new IOException("the browser closed"));
            for (Job j : r.jobs.values()) j.loaded.completeExceptionally(new IOException("the browser closed"));
        }
    }

    private static JsonValue ask(Running r, String session, String method, String params, long waitMs) throws Exception {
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
        if (r.closed) throw new IOException("the browser closed");
        r.wire.send("{\"id\":" + id + (session == null ? "" : ",\"sessionId\":\"" + Cdp.jsonEscape(session) + "\"")
                + ",\"method\":\"" + method + "\",\"params\":" + params + "}");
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
            case "Inspector.targetCrashed" -> { if (page) j.loaded.completeExceptionally(new IOException("the page crashed the browser's renderer")); }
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
            Consumer<Shot> watcher = j.page.watcher;
            if (j.live && watcher != null && !j.page.cancelled()) {
                try {
                    BufferedImage image = picture(data);
                    if (image != null) watcher.accept(new Shot(image, image.getWidth() / (double) j.page.width));
                } catch (RuntimeException e) { Debug.log("render view: " + e); }
            }
            tell(r, j.session, "Page.screencastFrameAck", "{\"sessionId\":" + ack + "}");
        }, wait, TimeUnit.MILLISECONDS);
    }

    private static BufferedImage picture(String data) {
        try { return data == null ? null : javax.imageio.ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(data))); }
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
            FETCHERS.execute(() -> {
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
        HttpMessage had = v == Verdict.FETCH ? kept(url) : null;
        if (had != null) {
            j.inFlight.incrementAndGet();
            FETCHERS.execute(() -> {
                try { fulfil(r, session, id, had, false); }
                finally { settled(j); }
            });
            return;
        }
        if (v == Verdict.REFUSE || !j.page.fetch) {
            tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"BlockedByClient\"}");
            return;
        }
        j.requests.incrementAndGet();
        j.inFlight.incrementAndGet();
        FETCHERS.execute(() -> {
            try {
                if (j.done || r.closed) return;
                HttpMessage got = fetched(url, r.userAgent, r.hints, r.ownPort);
                if (j.done || r.closed) return;
                if (got != null) fulfil(r, session, id, got, false);
                else tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            } catch (Exception e) {
                tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            } finally {
                settled(j);
            }
        });
    }

    private static void settled(Job j) {
        j.inFlight.decrementAndGet();
        j.lastActivity = System.currentTimeMillis();
    }

    private static void fulfil(Running r, String session, String id, HttpMessage response, boolean page) {
        try {
            ask(r, session, "Fetch.fulfillRequest", answer(id, response, page));
        } catch (Exception e) {
            // A header the browser will not take: the page is still shown, as plain a response as can be.
            if (page && !r.closed) {
                String type = response.header("Content-Type");
                HttpMessage bare = new HttpMessage(Bytes.concat(
                        ("HTTP/1.1 200 OK\r\n" + (type != null && plain(type) ? "Content-Type: " + type + "\r\n" : "") + "\r\n").getBytes(StandardCharsets.ISO_8859_1),
                        bodyOf(response)));
                tell(r, session, "Fetch.fulfillRequest", answer(id, bare, true));
            } else {
                tell(r, session, "Fetch.failRequest", "{\"requestId\":\"" + Cdp.jsonEscape(id) + "\",\"errorReason\":\"Failed\"}");
            }
        }
    }

    private static byte[] bodyOf(HttpMessage response) {
        HttpMessage m = response.copy();
        HttpClient.unpack(m);
        m.removeHeader("Content-Encoding");
        return m.body();
    }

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
                page.stop.thenRunAsync(() -> end(r, j), FRAMES);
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
        if (!r.closed && j.context != null) tell(r, null, "Target.disposeBrowserContext", "{\"browserContextId\":\"" + Cdp.jsonEscape(j.context) + "\"}");
        lastUsed = System.currentTimeMillis();
    }
}
