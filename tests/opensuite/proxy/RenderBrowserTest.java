package opensuite.proxy;

import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.core.Settings;
import opensuite.testkit.Expect;
import opensuite.testkit.Harness;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Render view's browser: what a page it draws is allowed to reach.
 *
 * <p>The rules are tested as they stand, without a browser. Where a browser is
 * installed, pages are then drawn for real against a server on this machine
 * that records every request it is sent, with additional requests off and on.
 */
public final class RenderBrowserTest {
    public static void run() {
        Harness.suite("RenderBrowser");
        rules();
        answers();
        if (!RenderBrowser.available()) {
            System.out.println("  (no browser is installed: the pages drawn for real were skipped)");
            return;
        }
        try { drawn(); }
        finally {
            RenderBrowser.shutdown();
            RenderBrowser.viaSocket = opensuite.core.Os.WINDOWS;
            RenderBrowser.idleMs = 120_000;
            RenderBrowser.loadMs = 10_000;
            RenderBrowser.settleMs = 3_000;
        }
    }

    private static void rules() {
        Harness.test("the page itself is answered from the stored response, whatever is allowed", () -> {
            Expect.equal(RenderBrowser.verdict("https://app.example/a", "Document", true, false, 0), RenderBrowser.Verdict.STORED, "with requests off");
            Expect.equal(RenderBrowser.verdict("https://app.example/a", "Document", true, true, 0), RenderBrowser.Verdict.STORED, "and on");
        });
        Harness.test("with additional requests off, nothing the page names is fetched", () -> {
            for (String type : new String[] { "Stylesheet", "Image", "Script", "Font", "XHR", "Fetch", "Media", "Other" })
                Expect.equal(RenderBrowser.verdict("http://app.example/x", type, false, false, 0), RenderBrowser.Verdict.REFUSE, type);
        });
        Harness.test("with additional requests on, only http and https addresses are fetched", () -> {
            Expect.equal(RenderBrowser.verdict("http://app.example/s.css", "Stylesheet", false, true, 0), RenderBrowser.Verdict.FETCH, "http");
            Expect.equal(RenderBrowser.verdict("HTTPS://app.example/i.png", "Image", false, true, 0), RenderBrowser.Verdict.FETCH, "https, however it is written");
            for (String url : new String[] { "file:///etc/passwd", "file://host/share/a.png", "jar:http://app.example/a.jar!/a.css",
                    "jar:file:///tmp/a.jar!/a", "ftp://app.example/a", "data:text/css,a", "blob:http://app.example/1", "ws://app.example/",
                    "chrome://version/", "view-source:http://app.example/", "\\\\host\\share\\a.png", "//app.example/a", "http://", "http:///a", "", null })
                Expect.equal(RenderBrowser.verdict(url, "Image", false, true, 0), RenderBrowser.Verdict.REFUSE, String.valueOf(url));
        });
        Harness.test("a frame, or the page moving elsewhere, is not loaded whatever is allowed", () -> {
            Expect.equal(RenderBrowser.verdict("http://app.example/frame", "Document", false, true, 0), RenderBrowser.Verdict.STAY, "requests on");
            Expect.equal(RenderBrowser.verdict("http://app.example/frame", "Document", false, false, 0), RenderBrowser.Verdict.STAY, "requests off");
            Expect.equal(RenderBrowser.verdict("file:///etc/passwd", "Document", false, true, 0), RenderBrowser.Verdict.STAY, "whatever its address");
            Expect.equal(RenderBrowser.verdict("http://app.example/x", null, false, true, 0), RenderBrowser.Verdict.REFUSE, "a request of no known kind");
        });
        Harness.test("requests that only tell a server the page was looked at are refused", () -> {
            for (String type : new String[] { "Ping", "CSPViolationReport", "Prefetch", "EventSource", "WebSocket" })
                Expect.equal(RenderBrowser.verdict("http://app.example/x", type, false, true, 0), RenderBrowser.Verdict.REFUSE, type);
        });
        Harness.test("the page's icon is not fetched: a tab shows it, the picture does not", () ->
                Expect.equal(RenderBrowser.verdict("http://app.example/favicon.ico", "Other", false, true, 0), RenderBrowser.Verdict.REFUSE, "the browser asks for it as a request of no particular kind"));
        Harness.test("a page cannot reach the browser's own control port", () -> {
            for (String host : new String[] { "127.0.0.1", "localhost", "LOCALHOST", "127.1.2.3", "[::1]", "a.localhost", "0.0.0.0" })
                Expect.equal(RenderBrowser.verdict("http://" + host + ":9222/json", "Fetch", false, true, 9222), RenderBrowser.Verdict.REFUSE, host);
            Expect.equal(RenderBrowser.verdict("http://127.0.0.1:8080/x", "Fetch", false, true, 9222), RenderBrowser.Verdict.FETCH, "another port of this machine is a target like any other");
            Expect.equal(RenderBrowser.verdict("http://app.example:9222/x", "Fetch", false, true, 9222), RenderBrowser.Verdict.FETCH, "as is the same port elsewhere");
        });
        Harness.test("an address is taken apart as written", () -> {
            RenderBrowser.Address a = RenderBrowser.Address.parse("https://user:pw@App.example:8443/a/b?c=d#e");
            Expect.equal(a.host, "App.example", "the host, without the user");
            Expect.equal(a.port, 8443, "the port");
            Expect.isTrue(a.secure, "https");
            Expect.equal(a.target, "/a/b?c=d", "the path and query, without the fragment");
            Expect.equal(RenderBrowser.Address.parse("http://app.example").target, "/", "no path is the root");
            Expect.equal(RenderBrowser.Address.parse("http://app.example?x=1").target, "/?x=1", "a query alone");
            Expect.equal(RenderBrowser.Address.parse("http://[::1]:8080/a").service().host(), "::1", "an IPv6 host");
            Expect.equal(RenderBrowser.Address.parse("http://[::1]/a").port, 80, "whose colons are not a port");
            Expect.isNull(RenderBrowser.Address.parse("http://app.example:99999/"), "a port that is none");
            Expect.isNull(RenderBrowser.Address.parse("http://app.example/a b"), "a space in the path");
            Expect.isNull(RenderBrowser.Address.parse("http://app.example/a\r\nX: y"), "a line break in the path");
        });
        Harness.test("a response is shown at the address its request was sent to", () -> {
            HttpMessage get = new HttpMessage("GET /a/b?c=1 HTTP/1.1\r\nHost: app.example\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            Expect.equal(RenderBrowser.addressOf(new HttpService("app.example", 443, true), get), "https://app.example/a/b?c=1", "https on its usual port");
            Expect.equal(RenderBrowser.addressOf(new HttpService("app.example", 8080, false), get), "http://app.example:8080/a/b?c=1", "another port");
            Expect.equal(RenderBrowser.addressOf(new HttpService("::1", 8080, false), get), "http://[::1]:8080/a/b?c=1", "an IPv6 host");
            HttpMessage viaProxy = new HttpMessage("GET http://other.example/x HTTP/1.1\r\nHost: other.example\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            Expect.equal(RenderBrowser.addressOf(new HttpService("app.example", 80, false), viaProxy), "http://app.example/x", "a whole address on the request line gives its path");
            HttpMessage options = new HttpMessage("OPTIONS * HTTP/1.1\r\nHost: app.example\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            Expect.equal(RenderBrowser.addressOf(new HttpService("app.example", 80, false), options), "http://app.example/", "a target that is no path");
            Expect.equal(RenderBrowser.addressOf(new HttpService("app.example", 80, false), null), "http://app.example/", "no request at all");
            Expect.isNull(RenderBrowser.addressOf(null, get), "nowhere it came from");
        });
    }

    private static void answers() {
        Harness.test("the page is given to the browser as found, without what would send it elsewhere", () -> {
            HttpMessage redirect = new HttpMessage(("HTTP/1.1 302 Found\r\nLocation: http://elsewhere.example/\r\nRefresh: 0;url=http://elsewhere.example/\r\n"
                    + "Content-Type: text/html\r\nContent-Length: 5\r\nSet-Cookie: a=b\r\nWWW-Authenticate: Basic\r\nContent-Disposition: attachment\r\n"
                    + "Content-Security-Policy: default-src 'self'\r\n\r\nhello").getBytes(StandardCharsets.ISO_8859_1));
            String json = RenderBrowser.answer("id\"1", redirect, true);
            Expect.isTrue(json.contains("\"requestId\":\"id\\\"1\""), "the request it answers, safely quoted");
            Expect.isTrue(json.contains("\"responseCode\":200"), "shown as found, so the body of a redirect is seen");
            for (String gone : new String[] { "Location", "Refresh", "Content-Length", "WWW-Authenticate", "Content-Disposition" })
                Expect.isFalse(json.contains("\"name\":\"" + gone + "\""), gone + " is left out");
            Expect.isTrue(json.contains("\"name\":\"Content-Type\",\"value\":\"text/html\""), "the type is kept");
            Expect.isTrue(json.contains("\"name\":\"Content-Security-Policy\""), "and the page's own policy still binds it");
            Expect.isTrue(json.contains("\"body\":\"aGVsbG8=\""), "the body");
        });
        Harness.test("a fetched resource keeps its status and its redirect", () -> {
            HttpMessage redirect = new HttpMessage("HTTP/1.1 301 Moved\r\nLocation: /b.css\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            String json = RenderBrowser.answer("7", redirect, false);
            Expect.isTrue(json.contains("\"responseCode\":301"), "the status");
            Expect.isTrue(json.contains("\"name\":\"Location\",\"value\":\"/b.css\""), "the browser follows it, and is asked about the next address too");
        });
        Harness.test("a header no browser would take is left out rather than refused", () -> {
            HttpMessage odd = new HttpMessage("HTTP/1.1 200 OK\r\nBad Name: x\r\nX-Ok: fine\r\nX-Ctl: a\u0001b\r\n\r\nx".getBytes(StandardCharsets.ISO_8859_1));
            String json = RenderBrowser.answer("7", odd, true);
            Expect.isFalse(json.contains("Bad Name"), "a name with a space");
            Expect.isFalse(json.contains("X-Ctl"), "a value with a control character");
            Expect.isTrue(json.contains("\"name\":\"X-Ok\""), "the rest is kept");
        });
        Harness.test("the suite's request for a resource carries the page's headers and its own framing", () -> {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", "Browser/1");
            headers.put("Referer", "http://app.example/");
            headers.put("Host", "evil.example");
            headers.put("Content-Length", "999");
            headers.put("X-Split", "a\r\nInjected: 1");
            HttpMessage m = RenderBrowser.request(RenderBrowser.Address.parse("http://app.example:8080/s.css?v=1"), "GET", headers, null);
            String text = new String(m.raw(), StandardCharsets.ISO_8859_1);
            Expect.isTrue(text.startsWith("GET /s.css?v=1 HTTP/1.1\r\nHost: app.example:8080\r\n"), "the request line and the host of the address");
            Expect.isTrue(text.contains("User-Agent: Browser/1\r\n") && text.contains("Referer: http://app.example/\r\n"), "the browser's headers");
            Expect.isFalse(text.contains("evil.example") || text.contains("999") || text.contains("Injected"), "none that would change where it goes or how it is framed");
            HttpMessage post = RenderBrowser.request(RenderBrowser.Address.parse("https://app.example/api"), "POST", Map.of(), "a=b".getBytes(StandardCharsets.ISO_8859_1));
            String posted = new String(post.raw(), StandardCharsets.ISO_8859_1);
            Expect.isTrue(posted.contains("Content-Length: 3\r\n") && posted.endsWith("\r\n\r\na=b"), "a body is sent with its length");
        });
        Harness.test("the browser is started with no way out but through the suite", () -> {
            List<String> cmd = RenderBrowser.command("/opt/browser", java.nio.file.Path.of("/tmp/p"), 4321, null);
            Expect.isTrue(cmd.contains("--proxy-server=http://127.0.0.1:4321"), "its proxy is a port of this process");
            Expect.isTrue(cmd.contains("--proxy-bypass-list=<-loopback>"), "for this machine's addresses too");
            Expect.isTrue(cmd.contains("--host-resolver-rules=MAP * ~NOTFOUND"), "and it resolves no name");
            Expect.isTrue(cmd.contains("--headless=new"), "no window");
            Expect.isFalse(cmd.contains("--no-sandbox"), "in its sandbox unless the setting says otherwise");
            for (String a : cmd) Expect.isFalse(a.startsWith("--remote-debugging-port"), "no control port unless the pipes cannot be had");
        });
        Harness.test("a browser whose launcher took its sandbox away is known by its own arguments", () -> {
            Expect.isTrue(RenderBrowser.withoutSandbox(List.of("--headless=new", "--no-sandbox", "--remote-debugging-pipe")), "a launcher added the switch");
            Expect.isFalse(RenderBrowser.withoutSandbox(List.of("--headless=new", "--remote-debugging-pipe")), "the arguments it was given");
            Expect.isFalse(RenderBrowser.withoutSandbox(List.of()), "arguments the system does not report");
        });
    }

    // ---- pages drawn for real ----

    /** A server on this machine that records the path of every request it is sent. */
    private static final class Recorder implements AutoCloseable {
        final ServerSocket socket;
        final List<String> seen = Collections.synchronizedList(new ArrayList<>());
        final Map<String, String[]> pages = new LinkedHashMap<>();

        Recorder() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread t = new Thread(() -> {
                while (!socket.isClosed()) {
                    try { Socket s = socket.accept(); new Thread(() -> serve(s)).start(); }
                    catch (IOException e) { return; }
                }
            }, "render-test-server");
            t.setDaemon(true);
            t.start();
        }

        int port() { return socket.getLocalPort(); }
        String at(String path) { return "http://127.0.0.1:" + port() + path; }

        /** Answer a path with a type and a body; a type of "302" answers with a redirect to the body. */
        void page(String path, String type, String body) { pages.put(path, new String[] { type, body }); }

        private void serve(Socket s) {
            try (s) {
                InputStream in = s.getInputStream();
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                for (int c, run = 0; run < 4 && (c = in.read()) >= 0; ) {
                    head.write(c);
                    run = (c == '\r' && run % 2 == 0) || (c == '\n' && run % 2 == 1) ? run + 1 : 0;
                }
                String line = head.toString(StandardCharsets.ISO_8859_1).split("\r\n", 2)[0];
                String[] parts = line.split(" ");
                if (parts.length < 2) return;
                seen.add(parts[1]);
                String[] page = pages.get(parts[1]);
                byte[] body = page == null ? new byte[0] : page[1].getBytes(StandardCharsets.UTF_8);
                String headers = page == null ? "HTTP/1.1 404 Not Found\r\n"
                        : page[0].equals("302") ? "HTTP/1.1 302 Found\r\nLocation: " + page[1] + "\r\n"
                        : "HTTP/1.1 200 OK\r\nContent-Type: " + page[0] + "\r\n";
                if (page != null && page[0].equals("302")) body = new byte[0];
                OutputStream out = s.getOutputStream();
                out.write((headers + "Access-Control-Allow-Origin: *\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(body);
                out.flush();
            } catch (IOException ignored) { }
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    private static HttpMessage html(String body) {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        return new HttpMessage(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length + "\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
    }

    /** The colour at a point of the picture, as red, green and blue. */
    private static String colour(RenderBrowser.Shot shot, int x, int y) {
        int rgb = shot.image.getRGB((int) (x * shot.scale), (int) (y * shot.scale));
        return ((rgb >> 16) & 255) + "," + ((rgb >> 8) & 255) + "," + (rgb & 255);
    }

    private static final String WHITE = "255,255,255", GREEN = "0,128,0", BLUE = "0,0,255", RED = "255,0,0";

    /** A box of a colour the stylesheet, an image, a script or a frame would give it, each in its own place down the page. */
    private static String box(String id) {
        return "<div id='" + id + "' style='position:absolute;left:0;top:" + ROW.get(id) + "px;width:100px;height:40px'></div>";
    }
    private static final Map<String, Integer> ROW = Map.of("inline", 0, "css", 50, "img", 100, "script", 150, "fetch", 200, "frame", 250, "file", 300, "jar", 350, "hop", 400);
    private static String at(RenderBrowser.Shot shot, String id) { return colour(shot, 20, ROW.get(id) + 20); }

    private static void drawn() {
        Settings settings = new Settings();
        // Where the system does not permit the browser's sandbox (a container, root), the browser is not started
        // until the setting allows it, and the pages are then drawn without scripts.
        boolean[] noSandbox = { false };
        try { RenderBrowser.render(new RenderBrowser.Page("http://app.example/", html("<p>x"), 400, 300, 1, false), settings); }
        catch (RenderBrowser.Unavailable e) {
            noSandbox[0] = e.sandbox;
            if (!e.sandbox) { Harness.test("the browser starts", () -> Expect.isTrue(false, e.getMessage())); return; }
        }
        if (noSandbox[0]) {
            Harness.test("without its sandbox the browser is not started until the setting allows it", () ->
                    Expect.isFalse(RenderBrowser.open(), "no browser was left running"));
            settings.setBool(BrowserFlags.NO_SANDBOX, true);
        }
        boolean scripts = !noSandbox[0];
        File local;
        try {
            local = File.createTempFile("render-local", ".css");
            Files.writeString(local.toPath(), "#file{background:rgb(255,0,0)}");
        } catch (IOException e) { throw new RuntimeException(e); }

        try (Recorder server = new Recorder()) {
            server.page("/s.css", "text/css", "#css{background:rgb(0,128,0)}");
            server.page("/a.js", "application/javascript", "document.getElementById('script').style.background='rgb(0,128,0)';"
                    + "fetch('/data').then(r=>r.text()).then(t=>{document.getElementById('fetch').style.background=t});");
            server.page("/data", "text/plain", "rgb(0,128,0)");
            server.page("/i.svg", "image/svg+xml", "<svg xmlns='http://www.w3.org/2000/svg' width='100' height='40'><rect width='100' height='40' fill='rgb(0,128,0)'/></svg>");
            server.page("/frame", "text/html", "<body style='margin:0;background:rgb(255,0,0)'>");
            server.page("/hop", "302", "/hop2");
            server.page("/hop2", "302", "/landed.css");
            server.page("/landed.css", "text/css", "#hop{background:rgb(0,128,0)}");
            server.page("/x.jar", "application/java-archive", "PK");
            String page = "<!doctype html><html><head><link rel=prefetch href='/prefetched'><link rel=stylesheet href='/s.css'><link rel=stylesheet href='/hop'>"
                    + "<link rel=stylesheet href='" + local.toURI() + "'>"
                    + "<link rel=stylesheet href='jar:" + server.at("/x.jar") + "!/a.css'></head><body style='margin:0;background:#fff'>"
                    + "<div style='position:absolute;left:0;top:0;width:100px;height:40px;background:rgb(0,0,255)'></div>"
                    + box("css") + box("script") + box("fetch") + box("file") + box("jar") + box("hop")
                    + "<img src='/i.svg' style='position:absolute;left:0;top:100px'>"
                    + "<img src='" + local.toURI() + "' style='position:absolute;left:200px;top:300px'>"
                    + "<img src='jar:" + server.at("/x.jar") + "!/a.png' style='position:absolute;left:200px;top:350px'>"
                    + "<iframe src='/frame' style='position:absolute;left:0;top:250px;width:100px;height:40px;border:0'></iframe>"
                    + "<object data='/frame' style='position:absolute;left:200px;top:250px;width:100px;height:40px'></object>"
                    + "<script src='/a.js'></script><script>new Image().src='/inline-script.png'</script>"
                    + "<a href='/ping-target' ping='/ping'>x</a></body></html>";
            HttpMessage response = html(page);
            String url = server.at("/app/page?x=1");

            Harness.test("with additional requests off, a page is drawn and nothing is sent anywhere", () -> {
                server.seen.clear();
                int refused = RenderBrowser.refusedConnections.get();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, response, 800, 600, 1, false), settings);
                Expect.equal(at(shot, "inline"), BLUE, "the page's own markup and inline style are drawn");
                Expect.equal(at(shot, "css"), WHITE, "its stylesheet is not applied");
                Expect.equal(at(shot, "img"), WHITE, "nor its image shown");
                Expect.equal(at(shot, "frame"), WHITE, "nor its frame");
                Expect.equal(server.seen.toString(), "[]", "the server is sent nothing");
                Expect.equal(RenderBrowser.refusedConnections.get(), refused, "and the browser tries no connection of its own");
                Expect.equal(shot.scripts, scripts, "scripts run only inside the sandbox");
            });

            Harness.test("with additional requests on, what the page names is fetched by the suite, over http only", () -> {
                server.seen.clear();
                int refused = RenderBrowser.refusedConnections.get();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, response, 800, 600, 1, true), settings);
                Expect.equal(at(shot, "inline"), BLUE, "the page's own markup");
                Expect.equal(at(shot, "css"), GREEN, "its stylesheet is applied");
                Expect.equal(at(shot, "img"), GREEN, "its image shown");
                Expect.equal(at(shot, "hop"), GREEN, "a stylesheet behind two redirects is reached");
                Expect.isTrue(server.seen.contains("/s.css") && server.seen.contains("/i.svg"), "the server is asked for them: " + server.seen);
                Expect.isTrue(server.seen.contains("/hop") && server.seen.contains("/hop2") && server.seen.contains("/landed.css"), "each step of a redirect is asked for by the suite: " + server.seen);
                Expect.equal(at(shot, "frame"), WHITE, "a frame is still not loaded");
                Expect.isFalse(server.seen.contains("/frame"), "nor asked for: " + server.seen);
                Expect.equal(at(shot, "file"), WHITE, "a file of this computer is not read");
                Expect.equal(at(shot, "jar"), WHITE, "nor an archive opened");
                Expect.isFalse(server.seen.contains("/x.jar"), "nor fetched: " + server.seen);
                Expect.isFalse(server.seen.contains("/ping"), "no ping is sent: " + server.seen);
                Expect.isFalse(server.seen.contains("/favicon.ico"), "the page's icon is not asked for: " + server.seen);
                Expect.isFalse(server.seen.contains("/prefetched"), "nor a page fetched ahead of need: " + server.seen);
                Expect.equal(server.seen.contains("/a.js"), scripts, "a script is fetched only when scripts run: " + server.seen);
                if (scripts) {
                    Expect.equal(at(shot, "script"), GREEN, "the script ran");
                    Expect.equal(at(shot, "fetch"), GREEN, "and what it fetched came back to it");
                    Expect.isTrue(server.seen.contains("/data") && server.seen.contains("/inline-script.png"), "its requests went by the suite: " + server.seen);
                } else {
                    Expect.equal(at(shot, "script"), WHITE, "no script ran");
                    Expect.isFalse(server.seen.contains("/data") || server.seen.contains("/inline-script.png"), "so none asked for anything: " + server.seen);
                }
                Expect.equal(RenderBrowser.refusedConnections.get(), refused, "the browser itself opened no connection");
            });

            Harness.test("an https page is drawn from the stored response without a connection", () -> {
                server.seen.clear();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page("https://app.example/a/b", html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 300, 1, false), settings);
                Expect.equal(colour(shot, 200, 150), GREEN, "the page");
                Expect.equal(shot.image.getWidth(), 400, "at the width asked for");
            });

            Harness.test("a redirect's own body is shown, and the page is not sent on", () -> {
                server.seen.clear();
                HttpMessage redirect = new HttpMessage(("HTTP/1.1 302 Found\r\nLocation: " + server.at("/frame") + "\r\nRefresh: 0;url=" + server.at("/frame")
                        + "\r\nContent-Type: text/html\r\n\r\n<meta http-equiv=refresh content='0;url=" + server.at("/frame") + "'>"
                        + "<body style='margin:0;background:rgb(0,0,255)'>").getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, redirect, 400, 300, 1, true), settings);
                Expect.equal(colour(shot, 200, 150), BLUE, "the body the redirect carried");
                Expect.isFalse(server.seen.contains("/frame"), "the page it points to is not opened: " + server.seen);
            });

            Harness.test("a long page is drawn whole, a dense display with more dots", () -> {
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0'><div style='height:3000px;background:rgb(0,128,0)'></div>"), 400, 300, 2, false), settings);
                Expect.equal(shot.image.getWidth(), 800, "two dots to a pixel across");
                Expect.equal(shot.image.getHeight(), 6000, "and down the whole page");
                Expect.isFalse(shot.cut, "which is not cut");
                Expect.equal(colour(shot, 200, 2990), GREEN, "to its foot");
            });

            Harness.test("a response the browser would save is refused, and the browser stays up for the next", () -> {
                HttpMessage binary = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n\r\n\u0000\u0001\u0002".getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.Unavailable why = null;
                try { RenderBrowser.render(new RenderBrowser.Page(url, binary, 400, 300, 1, false), settings); }
                catch (RenderBrowser.Unavailable e) { why = e; }
                Expect.notNull(why, "nothing is drawn");
                Expect.isTrue(why != null && why.page, "for this response's sake, not the browser's");
                Expect.isTrue(RenderBrowser.open(), "the browser is still there");
            });

            if (scripts) Harness.test("what a script opens outside the page's own requests reaches nothing", () -> {
                server.seen.clear();
                server.page("/w.js", "application/javascript", "fetch('/from-worker').catch(()=>{});");
                String sockets = "<body style='margin:0;background:#fff'><div id=done style='position:absolute;left:0;top:0;width:100px;height:40px'></div><script>"
                        + "try{new WebSocket('ws://127.0.0.1:" + server.port() + "/ws')}catch(e){}"
                        + "try{new Worker('/w.js')}catch(e){}"
                        + "try{navigator.sendBeacon('/beacon','x')}catch(e){}"
                        + "try{window.open('/popup')}catch(e){}"
                        + "try{new EventSource('/events')}catch(e){}"
                        + "document.getElementById('done').style.background='rgb(0,128,0)';</script>";
                for (boolean fetch : new boolean[] { false, true }) {
                    server.seen.clear();
                    RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(sockets), 400, 300, 1, fetch), settings);
                    Expect.equal(colour(shot, 20, 20), GREEN, "the script ran to its end");
                    for (String never : new String[] { "/ws", "/beacon", "/popup" })
                        Expect.isFalse(server.seen.contains(never), never + " is not asked for with requests " + (fetch ? "on" : "off") + ": " + server.seen);
                    if (!fetch) Expect.equal(server.seen.toString(), "[]", "with requests off, nothing at all");
                }
            });

            if (scripts) Harness.test("a script that never ends does not take the browser with it", () -> {
                RenderBrowser.loadMs = 1_500;
                RenderBrowser.settleMs = 300;
                RenderBrowser.Unavailable why = null;
                try { RenderBrowser.render(new RenderBrowser.Page(url, html("<body><script>for(;;){}</script>"), 400, 300, 1, false), settings); }
                catch (RenderBrowser.Unavailable e) { why = e; }
                RenderBrowser.loadMs = 10_000;
                RenderBrowser.settleMs = 3_000;
                Expect.isTrue(why != null && why.page, "the page is given up on");
                Expect.isTrue(RenderBrowser.open(), "the browser is still there");
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 300, 1, false), settings);
                Expect.equal(colour(shot, 10, 10), GREEN, "and draws the next page");
            });

            Harness.test("a page given up on is not drawn", () -> {
                RenderBrowser.Page given = new RenderBrowser.Page(url, response, 400, 300, 1, false);
                given.cancel();
                RenderBrowser.Unavailable why = null;
                try { RenderBrowser.render(given, settings); } catch (RenderBrowser.Unavailable e) { why = e; }
                Expect.isTrue(why != null && why.page, "it is passed over");
            });

            Harness.test("the browser is closed once nothing has been drawn for a while", () -> {
                Expect.isTrue(RenderBrowser.open(), "open after drawing");
                RenderBrowser.idleMs = 0;
                RenderBrowser.closeIfIdle();
                Expect.isFalse(RenderBrowser.open(), "closed when idle");
                RenderBrowser.idleMs = 120_000;
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 300, 1, false), settings);
                Expect.equal(colour(shot, 10, 10), GREEN, "and started again when next needed");
            });

            Harness.test("over the browser's socket, as on Windows, a page cannot reach the socket", () -> {
                RenderBrowser.shutdown();
                RenderBrowser.viaSocket = true;
                server.seen.clear();
                RenderBrowser.Shot first = render(new RenderBrowser.Page(url, response, 800, 600, 1, false), settings);
                Expect.equal(at(first, "inline"), BLUE, "a page is drawn the same way");
                Expect.equal(server.seen.toString(), "[]", "and with requests off nothing is sent");
                int port = RenderBrowser.ownPort();
                Expect.isTrue(port > 0, "the browser is on its socket");
                String reach = "<body style='margin:0;background:#fff'><img src='/i.svg' style='position:absolute;left:0;top:100px'>"
                        + "<img src='http://127.0.0.1:" + port + "/json/version'><link rel=stylesheet href='http://localhost:" + port + "/json/list'>";
                int refused = RenderBrowser.refusedOwnPort.get();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(reach), 800, 600, 1, true), settings);
                Expect.equal(at(shot, "img"), GREEN, "with requests on, the server is reached");
                Expect.equal(RenderBrowser.refusedOwnPort.get() - refused, 2, "and both requests to the browser's own port are refused");
                RenderBrowser.shutdown();
                RenderBrowser.viaSocket = opensuite.core.Os.WINDOWS;
            });
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            local.delete();
        }
    }

    private static RenderBrowser.Shot render(RenderBrowser.Page page, Settings settings) {
        try { return RenderBrowser.render(page, settings); }
        catch (RenderBrowser.Unavailable e) { throw new AssertionError("the browser did not draw the page: " + e.getMessage()); }
    }
}
