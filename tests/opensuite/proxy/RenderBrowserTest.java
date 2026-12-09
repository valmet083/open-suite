package opensuite.proxy;

import opensuite.core.Bytes;
import opensuite.core.HttpClient;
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
            for (String type : new String[] { "Ping", "CSPViolationReport", "WebSocket" })
                Expect.equal(RenderBrowser.verdict("http://app.example/x", type, false, true, 0), RenderBrowser.Verdict.REFUSE, type);
            for (String type : new String[] { "Prefetch", "EventSource" })
                Expect.equal(RenderBrowser.verdict("http://app.example/x", type, false, true, 0), RenderBrowser.Verdict.FETCH, type + " is a request of the page's like another");
        });
        Harness.test("a response with nothing in it, one sent to be saved, and JSON are not shown", () -> {
            Expect.isTrue(RenderBrowser.shows(html("<p>x")), "a page");
            Expect.isTrue(RenderBrowser.shows(new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nx".getBytes(StandardCharsets.ISO_8859_1))), "plain text");
            Expect.isTrue(RenderBrowser.shows(new HttpMessage("HTTP/1.1 302 Found\r\nLocation: /a\r\n\r\nmoved".getBytes(StandardCharsets.ISO_8859_1))), "a redirect with a body, of no stated type");
            Expect.isFalse(RenderBrowser.shows(new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1))), "no body");
            Expect.isFalse(RenderBrowser.shows(new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Disposition: Attachment; filename=a.html\r\n\r\n<p>x".getBytes(StandardCharsets.ISO_8859_1))), "an attachment");
            for (String type : new String[] { "application/json", "Application/JSON; charset=utf-8", "application/problem+json", "text/json" })
                Expect.isFalse(RenderBrowser.shows(new HttpMessage(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\n\r\n{}").getBytes(StandardCharsets.ISO_8859_1))), type);
            Expect.isFalse(RenderBrowser.shows(null), "nothing at all");
            Expect.isFalse(RenderBrowser.shows(new HttpMessage("GET / HTTP/1.1\r\nHost: a\r\n\r\nx".getBytes(StandardCharsets.ISO_8859_1))), "a request");
        });
        Harness.test("what was fetched for a page is kept by its address, up to a limit", () -> {
            RenderBrowser.forget();
            HttpMessage css = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\nCache-Control: no-store\r\n\r\na{}".getBytes(StandardCharsets.ISO_8859_1));
            Expect.isNull(RenderBrowser.kept("http://app.example/s.css"), "nothing to begin with");
            RenderBrowser.keep("http://app.example/s.css", css);
            Expect.isTrue(RenderBrowser.kept("http://app.example/s.css") == css, "kept, whatever it says of caching");
            Expect.isNull(RenderBrowser.kept("http://app.example/s.css?v=2"), "another address is another thing");
            RenderBrowser.keep("http://app.example/big", new HttpMessage(new byte[(int) RenderBrowser.KEEP_BYTES]));
            Expect.isNull(RenderBrowser.kept("http://app.example/big"), "a response that is more than may be kept in all is not kept");
            Expect.notNull(RenderBrowser.kept("http://app.example/s.css"), "and puts nothing else out");
            HttpMessage chunk = new HttpMessage(new byte[8 << 20]);
            for (int i = 0; i < 8; i++) RenderBrowser.keep("http://app.example/chunk" + i, chunk);
            Expect.isNull(RenderBrowser.kept("http://app.example/s.css"), "the least lately used goes when there is too much");
            Expect.notNull(RenderBrowser.kept("http://app.example/chunk7"), "the latest stays");
            RenderBrowser.forget();
            Expect.isNull(RenderBrowser.kept("http://app.example/chunk7"), "and all of it can be forgotten");
        });
        Harness.test("an address counts towards what is kept, and a long one is known by its digest", () -> {
            RenderBrowser.forget();
            HttpMessage css = new HttpMessage("HTTP/1.1 200 OK\r\n\r\na{}".getBytes(StandardCharsets.ISO_8859_1));
            String long1 = "http://app.example/?" + "a".repeat(1 << 20), long2 = long1.substring(0, long1.length() - 1) + "b";
            RenderBrowser.keep(long1, css);
            Expect.isTrue(RenderBrowser.kept(long1) == css, "an address of a megabyte is found again");
            Expect.isNull(RenderBrowser.kept(long2), "and one that differs in its last letter is not");
            // A megabyte of address each: listed whole they would be far more than may be kept.
            for (int i = 0; i < 300; i++) RenderBrowser.keep(long1 + i, css);
            Expect.notNull(RenderBrowser.kept(long1), "three hundred such addresses are all kept");
            // Short responses at addresses as long as are listed whole: the addresses are what fills it.
            String stem = "http://app.example/" + "p".repeat(RenderBrowser.KEEP_ADDRESS - 40) + "/";
            int fit = (int) (RenderBrowser.KEEP_BYTES / (2L * RenderBrowser.KEEP_ADDRESS));
            for (int i = 0; i < fit + 1000; i++) RenderBrowser.keep(stem + i, css);
            Expect.isNull(RenderBrowser.kept(long1), "addresses alone come to the limit");
            Expect.isNull(RenderBrowser.kept(stem + 0), "the first of them went");
            Expect.notNull(RenderBrowser.kept(stem + (fit + 999)), "the last is there");
            RenderBrowser.forget();
        });
        Harness.test("what was being fetched when everything was forgotten is not kept after it", () -> {
            RenderBrowser.forget();
            HttpMessage css = new HttpMessage("HTTP/1.1 200 OK\r\n\r\na{}".getBytes(StandardCharsets.ISO_8859_1));
            int began = RenderBrowser.era();
            RenderBrowser.keep("http://app.example/before", css, began);
            Expect.notNull(RenderBrowser.kept("http://app.example/before"), "kept while nothing was forgotten");
            RenderBrowser.forget();
            RenderBrowser.keep("http://app.example/late", css, began);
            Expect.isNull(RenderBrowser.kept("http://app.example/late"), "a fetch that began before is not kept");
            RenderBrowser.keep("http://app.example/after", css, RenderBrowser.era());
            Expect.notNull(RenderBrowser.kept("http://app.example/after"), "one that began after is");
            RenderBrowser.forget();
        });
        Harness.test("a thread that was told to stop does not close the file of kept responses", () -> {
            java.nio.file.Path dir;
            try { dir = java.nio.file.Files.createTempDirectory("opensuite-render-kept"); }
            catch (java.io.IOException e) { throw new AssertionError(e); }
            RenderBrowser.keepOnDisk(dir);
            try {
                HttpMessage css = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\n\r\nbody{}".getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.keep("http://app.example/before.css", css);
                Thread.currentThread().interrupt();
                RenderBrowser.keep("http://app.example/stopped.css", css);
                Expect.isTrue(Thread.interrupted(), "the thread is still told to stop afterwards");
                RenderBrowser.keep("http://app.example/after.css", css);
                for (String name : new String[] { "before", "stopped", "after" })
                    Expect.isTrue(RenderBrowser.kept("http://app.example/" + name + ".css") != null, "kept and read back: " + name);
            } finally {
                Thread.interrupted();
                RenderBrowser.keepOnDisk(null);
            }
        });
        Harness.test("with a file to keep them in, responses are kept there and not in memory", () -> {
            java.nio.file.Path dir;
            try { dir = java.nio.file.Files.createTempDirectory("opensuite-render-kept"); }
            catch (java.io.IOException e) { throw new RuntimeException(e); }
            try {
                RenderBrowser.keepOnDisk(dir);
                HttpMessage css = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\n\r\na{}".getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.keep("http://app.example/s.css", css);
                HttpMessage back = RenderBrowser.kept("http://app.example/s.css");
                Expect.isTrue(back != css && java.util.Arrays.equals(back.raw(), css.raw()), "read back from the file, the same");
                java.io.File[] files = dir.toFile().listFiles();
                Expect.isTrue(files != null && files.length == 1, "one file");
                // More than is ever kept in memory, and each more than was once kept of one response.
                byte[] large = new byte[20 << 20];
                for (int i = 0; i < large.length; i += 4096) large[i] = (byte) (i >> 12);
                for (int i = 0; i < 5; i++) { large[0] = (byte) i; RenderBrowser.keep("http://app.example/large" + i, new HttpMessage(large)); }
                for (int i = 0; i < 5; i++) {
                    HttpMessage got = RenderBrowser.kept("http://app.example/large" + i);
                    Expect.isTrue(got != null && got.length() == large.length && got.raw()[0] == (byte) i && got.raw()[8192] == 2, "all of large" + i + " is there");
                }
                Expect.notNull(RenderBrowser.kept("http://app.example/s.css"), "and nothing went to make room");
                RenderBrowser.Kept listed = RenderBrowser.listed("http://app.example/large0");
                RenderBrowser.forget();
                Expect.isNull(RenderBrowser.kept("http://app.example/large0"), "forgotten");
                Expect.isNull(listed.response(), "what a request was about to be answered with is gone with the file");
                files = dir.toFile().listFiles();
                Expect.isTrue(files != null && files.length == 0, "and the file with it");
                RenderBrowser.keep("http://app.example/s.css", css);
                Expect.notNull(RenderBrowser.kept("http://app.example/s.css"), "what is fetched next goes to a new one");
            } finally {
                RenderBrowser.keepOnDisk(null);
                java.io.File[] files = dir.toFile().listFiles();
                if (files != null) for (java.io.File f : files) f.delete();
                dir.toFile().delete();
            }
            Expect.isNull(RenderBrowser.kept("http://app.example/s.css"), "and nothing is carried over when the file is given up");
        });
        Harness.test("the page's icon and a service worker's script are not fetched; a worker's script is", () -> {
            String icon = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8";
            Expect.isTrue(RenderBrowser.unwanted("Other", icon, null), "the icon: a tab shows it, the picture does not");
            Expect.isTrue(RenderBrowser.unwanted("Other", "*/*", "script"), "a service worker would outlive the page");
            Expect.isFalse(RenderBrowser.unwanted("Other", "*/*", null), "a worker's script, which the browser asks for the same way");
            Expect.isFalse(RenderBrowser.unwanted("Other", null, null), "or with no word of what it accepts");
            Expect.isFalse(RenderBrowser.unwanted("Image", icon, null), "an image the page shows is an image");
            Expect.equal(RenderBrowser.verdict("http://app.example/w.js", "Other", false, true, 0), RenderBrowser.Verdict.FETCH, "and is fetched like the rest");
            Expect.equal(RenderBrowser.verdict("http://app.example/w.js", "Other", false, false, 0), RenderBrowser.Verdict.REFUSE, "when requests are allowed");
        });
        Harness.test("a page cannot reach the browser's own control port", () -> {
            // This machine goes by more names and numbers than can be listed, so the port alone decides.
            for (String host : new String[] { "127.0.0.1", "localhost", "LOCALHOST", "127.1.2.3", "[::1]", "a.localhost", "0.0.0.0",
                    "[::ffff:127.0.0.1]", "[::ffff:7f00:1]", "[0:0:0:0:0:0:0:1]", "[::]", "localhost.", "0", "2130706433", "0x7f.0.0.1", "app.example" })
                Expect.equal(RenderBrowser.verdict("http://" + host + ":9222/json", "Fetch", false, true, 9222), RenderBrowser.Verdict.REFUSE, host);
            Expect.equal(RenderBrowser.verdict("http://127.0.0.1:8080/x", "Fetch", false, true, 9222), RenderBrowser.Verdict.FETCH, "another port of this machine is a target like any other");
            Expect.equal(RenderBrowser.verdict("http://127.0.0.1:9222/x", "Fetch", false, true, 0), RenderBrowser.Verdict.FETCH, "and with the browser on its pipes there is no such port");
        });
        Harness.test("the folder a test gives is where the browser looks for programs first", () -> {
            RenderBrowser.programsFirst = "/opensuite/test/programs";
            try {
                ProcessBuilder pb = RenderBrowser.surrounded(new ProcessBuilder("browser"), java.nio.file.Path.of("profile"));
                String path = pb.environment().get("PATH");
                Expect.isTrue(path != null && (path.equals("/opensuite/test/programs") || path.startsWith("/opensuite/test/programs" + java.io.File.pathSeparator)), "ahead of the rest: " + path);
            } finally {
                RenderBrowser.programsFirst = null;
            }
            Expect.isFalse(String.valueOf(RenderBrowser.surrounded(new ProcessBuilder("browser"), java.nio.file.Path.of("profile")).environment().get("PATH")).contains("/opensuite/test/programs"),
                    "and nowhere when none is given");
        });
        Harness.test("only the browser's refusal for want of a click is taken as its word that it starts no program", () -> {
            String at = "'" + RenderBrowser.NOWHERE + "'";
            Expect.isTrue(RenderBrowser.refusedUnasked("Not allowed to launch " + at + " because a user gesture is required."), "what it says once the one time is gone");
            Expect.isFalse(RenderBrowser.refusedUnasked("Not allowed to launch " + at + "."), "stopped by something else, the one time is still there");
            Expect.isFalse(RenderBrowser.refusedUnasked("Failed to launch " + at + " because the scheme does not have a registered handler."), "nor is this it");
            Expect.isFalse(RenderBrowser.refusedUnasked("Not allowed to launch 'mailto:a@app.example' because a user gesture is required."), "nor what it says of another address");
            Expect.isFalse(RenderBrowser.refusedUnasked(null), "nor nothing");
        });
        Harness.test("the address a response from nowhere is shown at is not looked up", () -> {
            for (String host : new String[] { "invalid", "INVALID", "opensuite.invalid", "a.b.Invalid", "x.invalid.", "invalid." })
                Expect.equal(RenderBrowser.verdict("http://" + host + "/x.css", "Stylesheet", false, true, 0), RenderBrowser.Verdict.REFUSE, host);
            Expect.equal(RenderBrowser.verdict("http://invalid.example/x.css", "Stylesheet", false, true, 0), RenderBrowser.Verdict.FETCH, "a name that only begins so is a name like any other");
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
        Harness.test("the suite's request for a resource is its own, and says nothing a page chose", () -> {
            Map<String, String> sent = new LinkedHashMap<>();
            sent.put("Sec-Ch-Ua-Platform", "\"Linux\"");
            sent.put("X-Page", "chosen by the page");
            sent.put("sec-ch-ua", "\"Chromium\";v=\"1\"");
            sent.put("Sec-Ch-Ua-Mobile", "?0\r\nInjected: 1");
            Map<String, String> hints = RenderBrowser.hints(sent);
            Expect.equal(hints.toString(), "{Sec-Ch-Ua=\"Chromium\";v=\"1\", Sec-Ch-Ua-Platform=\"Linux\"}", "of a browser's own request, only how it names its make is taken");
            HttpMessage m = RenderBrowser.request(RenderBrowser.Address.parse("http://app.example:8080/s.css?v=1"), "Browser/1", hints);
            String text = new String(m.raw(), StandardCharsets.ISO_8859_1);
            Expect.equal(text, "GET /s.css?v=1 HTTP/1.1\r\nHost: app.example:8080\r\nCache-Control: max-age=0\r\nSec-Ch-Ua: \"Chromium\";v=\"1\"\r\nSec-Ch-Ua-Platform: \"Linux\"\r\n"
                    + "Accept-Language: en-US;q=0.9,en;q=0.8\r\nUser-Agent: Browser/1\r\n"
                    + "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7\r\n"
                    + "Sec-Fetch-Site: none\r\nSec-Fetch-Mode: navigate\r\nSec-Fetch-User: ?1\r\nSec-Fetch-Dest: document\r\nAccept-Encoding: gzip, deflate, br\r\nConnection: close\r\n\r\n",
                    "a GET of the address with the same headers every time, and no body");
            String odd = new String(RenderBrowser.request(RenderBrowser.Address.parse("https://app.example/"), "Browser/1\r\nInjected: 1", Map.of("X\r\nInjected", "1")).raw(), StandardCharsets.ISO_8859_1);
            Expect.isFalse(odd.contains("Injected") || odd.contains("User-Agent"), "a name for the browser that would add a line is left out");
            Expect.isTrue(new String(RenderBrowser.request(RenderBrowser.Address.parse("https://app.example/"), null, null).raw(), StandardCharsets.ISO_8859_1)
                    .startsWith("GET / HTTP/1.1\r\nHost: app.example\r\n"), "with nothing known of the browser it is still a request");
        });
        Harness.test("where a response sends its reader on to is worked out from where it was asked for", () -> {
            java.util.function.BiFunction<Integer, String, HttpMessage> answer = (status, to) ->
                    new HttpMessage(("HTTP/1.1 " + status + " X\r\n" + (to == null ? "" : "Location: " + to + "\r\n") + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            String at = "http://app.example:8080/a/b?c=1";
            Expect.equal(RenderBrowser.moved(at, answer.apply(302, "/x")), "http://app.example:8080/x", "a path on the same host");
            Expect.equal(RenderBrowser.moved(at, answer.apply(301, "y?z=2#frag")), "http://app.example:8080/a/y?z=2", "a relative one, without what follows a #");
            Expect.equal(RenderBrowser.moved(at, answer.apply(307, "https://other.example/")), "https://other.example/", "a whole address");
            Expect.equal(RenderBrowser.moved(at, answer.apply(308, "file:///etc/passwd")), "file:///etc/passwd", "an address of another kind is given as it is, and is refused where it is asked about");
            Expect.equal(RenderBrowser.verdict("file:///etc/passwd", "Other", false, true, 0), RenderBrowser.Verdict.REFUSE, "as this one is");
            Expect.isNull(RenderBrowser.moved(at, answer.apply(200, "/x")), "a response that is not a redirect sends nowhere");
            Expect.equal(RenderBrowser.moved("http://b.example", answer.apply(302, "c")), "http://b.example/c", "a name read against an address with nothing after its host stays on that host");
            Expect.equal(RenderBrowser.moved("http://b.example?x=1", answer.apply(302, "c")), "http://b.example/c", "and against one with only a question after it");
            Expect.equal(RenderBrowser.moved("http://b.example:8080", answer.apply(302, "?y=2")), "http://b.example:8080/?y=2", "and a question alone is put to its root");
            Expect.equal(RenderBrowser.moved("http://b|.example", answer.apply(302, "c")), "http://b|.example/c", "the same for an address read the other way");
            Expect.isNull(RenderBrowser.moved(at, answer.apply(304, "/x")), "nor one that only says nothing changed");
            Expect.isNull(RenderBrowser.moved(at, answer.apply(302, null)), "nor a redirect that does not say where");
            Expect.equal(RenderBrowser.moved(at, answer.apply(302, "/r/x y.txt")), "http://app.example:8080/r/x%20y.txt", "a space in it is spelt out");
            // An address with a | in it is one the usual reading will not take.
            String odd = "http://app.example/r/a|b.txt?x=1";
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "next.txt")), "http://app.example/r/next.txt", "a relative one from an address with a | in it");
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "../up/./here?q=1")), "http://app.example/up/here?q=1", "with its dots worked out");
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "/x|y")), "http://app.example/x|y", "a path");
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "?n=2")), "http://app.example/r/a|b.txt?n=2", "a query alone");
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "//other.example/z")), "http://other.example/z", "another host, the same way");
            Expect.equal(RenderBrowser.moved(odd, answer.apply(302, "https://other.example/z|")), "https://other.example/z|", "a whole address");
        });
        Harness.test("the browser's messages are told apart however their bytes arrive", () -> {
            RenderBrowser.Messages m = new RenderBrowser.Messages(16);
            java.util.function.Consumer<String> arrive = s -> { byte[] b = s.getBytes(StandardCharsets.UTF_8); m.add(b, b.length); };
            arrive.accept("ab\0cd");
            Expect.equal(m.next(), "ab", "one whole message");
            Expect.isNull(m.next(), "the start of the next waits for its end");
            arrive.accept("e\0\0");
            Expect.equal(m.next(), "cde", "which may come in another read");
            Expect.equal(m.next(), "", "a message of nothing");
            Expect.isNull(m.next(), "and no more");
            arrive.accept("0123456789abcdefghij");
            Expect.isNull(m.next(), "a message longer than is taken");
            arrive.accept("klm");
            Expect.isNull(m.next(), "is not held, however much of it comes");
            arrive.accept("n\0ok\0");
            Expect.equal(m.next(), "ok", "and the one after it is read");
        });
        Harness.test("a response that unpacks to more than a page is handed is not handed over", () -> {
            HttpMessage fits = new HttpMessage(Bytes.concat("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\nContent-Encoding: gzip\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), gzip("body{}".getBytes(StandardCharsets.ISO_8859_1), 1)));
            String json = RenderBrowser.answer("1", fits, false);
            Expect.isTrue(json.contains("\"body\":\"" + java.util.Base64.getEncoder().encodeToString("body{}".getBytes(StandardCharsets.ISO_8859_1)) + "\""), "one that fits is handed over unpacked");
            Expect.isFalse(json.contains("Content-Encoding"), "and no longer said to be packed");
            byte[] zeros = new byte[1 << 20];
            HttpMessage bomb = new HttpMessage(Bytes.concat("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), gzip(zeros, (RenderBrowser.maxFetched() >> 20) + 1)));
            Expect.isTrue(bomb.length() < (1 << 20), "small as it arrives: " + bomb.length() + " bytes");
            boolean refused = false;
            try { RenderBrowser.answer("1", bomb, false); } catch (RenderBrowser.TooLarge e) { refused = true; }
            Expect.isTrue(refused, "one that unpacks past the limit is refused, not unpacked");
            for (String packing : new String[] { "gzip", "x-opensuite-unknown" }) {
                HttpMessage odd = new HttpMessage(("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\nContent-Encoding: " + packing + "\r\n\r\nbody{}").getBytes(StandardCharsets.ISO_8859_1));
                boolean packed = false;
                try { RenderBrowser.answer("1", odd, false); } catch (RenderBrowser.Packed e) { packed = true; }
                Expect.isTrue(packed, "one that cannot be unpacked is not handed over as it came: " + packing);
            }
            for (String none : new String[] { "identity", "Identity, identity", "", " , " }) {
                HttpMessage said = new HttpMessage(("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\nContent-Encoding: " + none + "\r\n\r\nbody{}").getBytes(StandardCharsets.ISO_8859_1));
                Expect.isTrue(RenderBrowser.unpacked(said) == said, "one said to be packed in no way is handed over as it is: [" + none + "]");
            }
            HttpMessage plain = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: text/css\r\n\r\nbody{}".getBytes(StandardCharsets.ISO_8859_1));
            Expect.isTrue(RenderBrowser.unpacked(plain) == plain, "one that was never packed is handed over as it is, without a copy");
        });
        Harness.test("how much is taken at once follows the memory there is", () -> {
            Expect.equal(RenderBrowser.maxFetched(8L << 30), 75 << 20, "a page is handed a response as large as the reference hands it");
            Expect.equal(RenderBrowser.maxFetched(512L << 20), 32 << 20, "a sixteenth of the memory where that is less");
            Expect.equal(RenderBrowser.maxFetched(16L << 20), 4 << 20, "and a stylesheet's worth at the least");
            Expect.equal(RenderBrowser.maxMessage(8L << 30), 128 << 20, "a message from the browser has its limit");
            Expect.equal(RenderBrowser.maxMessage(2L << 30), 64 << 20, "a thirty-second of the memory where that is less");
            Expect.equal(RenderBrowser.maxMessage(256L << 20), 32 << 20, "and a picture's worth at the least");
        });
        Harness.test("the browser is started with no way out but through the suite", () -> {
            List<String> cmd = RenderBrowser.command("/opt/browser", java.nio.file.Path.of("/tmp/p"), 4321, null, null);
            for (String a : cmd) Expect.isFalse(a.startsWith("--user-agent"), "until it has said what it calls itself, it is not told what to");
            Expect.equal(RenderBrowser.withWindow("Mozilla/5.0 (X11) HeadlessChrome/1.0.0.0 Safari/537.36"), "Mozilla/5.0 (X11) Chrome/1.0.0.0 Safari/537.36", "then it is the same name without the word for having no window");
            Expect.isNull(RenderBrowser.withWindow("Mozilla\r\n--no-sandbox"), "and a name that is not one line is no name");
            Expect.isTrue(RenderBrowser.command("/opt/browser", java.nio.file.Path.of("/tmp/p"), 4321, null, "Mozilla/5.0 (X11) Chrome/1.0.0.0").contains("--user-agent=Mozilla/5.0 (X11) Chrome/1.0.0.0"),
                    "given to it as it starts");
            Expect.isTrue(cmd.contains("--proxy-server=http://127.0.0.1:4321"), "its proxy is a port of this process");
            Expect.isTrue(cmd.contains("--proxy-bypass-list=<-loopback>"), "for this machine's addresses too");
            Expect.isTrue(cmd.contains("--disable-backgrounding-occluded-windows") && cmd.contains("--disable-renderer-backgrounding"),
                    "a page it counts as covered is drawn, and runs, all the same");
            Expect.isTrue(cmd.contains("--host-resolver-rules=MAP * ~NOTFOUND"), "and it resolves no name");
            Expect.isTrue(cmd.contains("--webrtc-ip-handling-policy=disable_non_proxied_udp"), "and a page's WebRTC has no address to send from");
            Expect.isTrue(cmd.contains("--headless=new"), "no window");
            Expect.isFalse(cmd.contains("--no-sandbox"), "in its sandbox unless the setting says otherwise");
            for (String a : cmd) Expect.isFalse(a.startsWith("--remote-debugging-port"), "no control port unless the pipes cannot be had");
        });
    }

    /** A body packed with gzip: {@code piece}, {@code times} over. */
    private static byte[] gzip(byte[] piece, int times) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream g = new java.util.zip.GZIPOutputStream(packed)) {
            for (int i = 0; i < times; i++) g.write(piece);
        } catch (IOException e) { throw new AssertionError(e); }
        return packed.toByteArray();
    }

    // ---- pages drawn for real ----

    /** A server on this machine that records the path of every request it is sent. */
    private static final class Recorder implements AutoCloseable {
        final ServerSocket socket;
        final List<String> seen = Collections.synchronizedList(new ArrayList<>());
        final Map<String, String[]> pages = new LinkedHashMap<>();
        /** Each request as it was sent, by its path. */
        final Map<String, String> heads = new java.util.concurrent.ConcurrentHashMap<>();
        /** Answers sent byte for byte as they are here, by path. */
        final Map<String, byte[]> whole = new java.util.concurrent.ConcurrentHashMap<>();
        /** Paths that are never answered, and how many requests for them the other end gave up. */
        final java.util.Set<String> held = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.atomic.AtomicInteger letGo = new java.util.concurrent.atomic.AtomicInteger();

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
                heads.put(parts[1], head.toString(StandardCharsets.ISO_8859_1));
                if (held.contains(parts[1])) {
                    try { while (in.read() >= 0) { } } catch (IOException gone) { }
                    letGo.incrementAndGet();
                    return;
                }
                byte[] ready = whole.get(parts[1]);
                if (ready != null) { OutputStream to = s.getOutputStream(); to.write(ready); to.flush(); return; }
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

    /** The colour at a point of the picture: one of the four the pages here are painted in, or its red, green and blue. */
    private static String colour(RenderBrowser.Shot shot, int x, int y) {
        int rgb = shot.image.getRGB((int) (x * shot.scale), (int) (y * shot.scale));
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, bl = rgb & 255;
        // A little is allowed for how a system's browser draws a flat colour.
        if (r > 245 && g > 245 && bl > 245) return WHITE;
        if (r < 12 && g > 116 && g < 140 && bl < 12) return GREEN;
        if (r < 12 && g < 12 && bl > 243) return BLUE;
        if (r > 243 && g < 12 && bl < 12) return RED;
        return r + "," + g + "," + bl;
    }

    private static final String WHITE = "white", GREEN = "green", BLUE = "blue", RED = "red";

    /** A box of a colour the stylesheet, an image, a script or a frame would give it, each in its own place down the page. */
    private static String box(String id) {
        return "<div id='" + id + "' style='position:absolute;left:0;top:" + ROW.get(id) + "px;width:100px;height:40px'></div>";
    }
    private static final Map<String, Integer> ROW = Map.of("inline", 0, "css", 50, "img", 100, "script", 150, "fetch", 200, "frame", 250, "file", 300, "jar", 350, "hop", 400, "js", 450);
    private static String at(RenderBrowser.Shot shot, String id) { return colour(shot, 20, ROW.get(id) + 20); }

    private static void drawn() {
        Settings settings = new Settings();
        // Where the system does not permit the browser's sandbox (a container, root), the browser is not started
        // until the setting allows it.
        boolean[] noSandbox = { false };
        try { RenderBrowser.render(new RenderBrowser.Page("http://app.example/", html("<p>x"), 400, 1, false), settings); }
        catch (RenderBrowser.Unavailable e) {
            noSandbox[0] = e.sandbox;
            if (!e.sandbox) { Harness.test("the browser starts", () -> Expect.isTrue(false, e.getMessage())); return; }
        }
        if (noSandbox[0]) {
            Harness.test("without its sandbox the browser is not started until the setting allows it", () ->
                    Expect.isFalse(RenderBrowser.open(), "no browser was left running"));
            settings.setBool(BrowserFlags.NO_SANDBOX, true);
        }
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
                    + box("css") + box("script") + box("fetch") + box("file") + box("jar") + box("hop") + box("js")
                    + "<img src='/i.svg' style='position:absolute;left:0;top:100px'>"
                    + "<img src='" + local.toURI() + "' style='position:absolute;left:200px;top:300px'>"
                    + "<img src='jar:" + server.at("/x.jar") + "!/a.png' style='position:absolute;left:200px;top:350px'>"
                    + "<iframe src='/frame' style='position:absolute;left:0;top:250px;width:100px;height:40px;border:0'></iframe>"
                    + "<object data='/frame' style='position:absolute;left:200px;top:250px;width:100px;height:40px'></object>"
                    + "<script src='/a.js'></script><script>document.getElementById('js').style.background='rgb(0,128,0)';new Image().src='/inline-script.png'</script>"
                    + "<a href='/ping-target' ping='/ping'>x</a></body></html>";
            HttpMessage response = html(page);
            String url = server.at("/app/page?x=1");

            server.page("/prefetched", "text/html", "<p>ahead");

            Harness.test("with additional requests off, a page is drawn and nothing is sent anywhere", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, response, 800, 1, false), settings);
                Expect.equal(at(shot, "inline"), BLUE, "the page's own markup and inline style are drawn");
                Expect.equal(at(shot, "css"), WHITE, "its stylesheet is not applied");
                Expect.equal(at(shot, "img"), WHITE, "nor its image shown");
                Expect.equal(at(shot, "frame"), WHITE, "nor its frame");
                Expect.equal(at(shot, "js"), GREEN, "its own script runs, as in a browser");
                Expect.equal(at(shot, "script"), WHITE, "a script it names is not fetched, so does not");
                Expect.equal(server.seen.toString(), "[]", "the server is sent nothing");
            });

            Harness.test("with additional requests on, what the page names is fetched by the suite, over http only", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, response, 800, 1, true), settings);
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
                Expect.isTrue(server.seen.contains("/prefetched"), "what the page asks for ahead of need is fetched like the rest: " + server.seen);
                Expect.equal(at(shot, "js"), GREEN, "the page's own script ran");
                Expect.equal(at(shot, "script"), GREEN, "as did the script it names, once fetched");
                Expect.equal(at(shot, "fetch"), GREEN, "and what that fetched came back to it");
                Expect.isTrue(server.seen.contains("/a.js") && server.seen.contains("/data") && server.seen.contains("/inline-script.png"),
                        "what scripts ask for goes by the suite: " + server.seen);
            });

            Harness.test("what the suite fetches for a page carries no cookie, and does not say where the page was seen", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                server.heads.clear();
                HttpMessage sets = new HttpMessage(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nSet-Cookie: fromheader=1; Path=/\r\n\r\n"
                        + "<body style='margin:0;background:#fff'><div id=c style='position:absolute;left:0;top:0;width:100px;height:40px'></div>"
                        + "<script>document.cookie='fromscript=1; path=/';"
                        + "if(document.cookie.indexOf('fromscript=1')>=0&&navigator.userAgent.indexOf('Headless')<0&&navigator.userAgent.indexOf('Chrome/')>0)document.getElementById('c').style.background='rgb(0,128,0)';"
                        + "var i=new Image();i.src='/after-cookie.png';document.body.appendChild(i);try{new Worker('/w2.js')}catch(e){}</script>").getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, sets, 400, 1, true), settings);
                Expect.equal(colour(shot, 20, 20), GREEN, "the page has its cookies, and its scripts are told of a browser with a window");
                String head = server.heads.get("/after-cookie.png");
                Expect.notNull(head, "what it then asks for is fetched: " + server.seen);
                String lower = head == null ? "" : head.toLowerCase(java.util.Locale.ROOT);
                Expect.isFalse(lower.contains("\ncookie:"), "without a cookie: " + head);
                Expect.isFalse(lower.contains("\nreferer:"), "and without the page's address: " + head);
                Expect.isTrue(lower.contains("\nuser-agent:") && !lower.contains("headless"), "as a browser with a window would ask: " + head);
                Expect.isTrue(lower.contains("\nsec-ch-ua: ") && lower.contains("\nsec-ch-ua-mobile: ") && lower.contains("\nsec-ch-ua-platform: "), "naming its make as the browser itself does: " + head);
                String worker = server.heads.get("/w2.js");
                Expect.isTrue(worker != null && worker.toLowerCase(java.util.Locale.ROOT).contains("\nuser-agent: mozilla"), "a worker's script included: " + worker);
            });

            Harness.test("only a GET of the suite's own making is sent for a page, and the suite follows where it leads", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                server.heads.clear();
                server.page("/told.txt", "text/plain", "told");
                server.page("/moved", "302", "/moved2");
                server.page("/moved2", "302", "/arrived.txt");
                server.page("/arrived.txt", "text/plain", "arrived");
                String green = ".style.background='rgb(0,128,0)'";
                String asks = "<!doctype html><body style='margin:0;background:#fff'>" + box("fetch") + box("hop") + box("script") + box("js") + "<script>"
                        + "fetch('/told.txt',{headers:{'X-Page':'1','Accept-Language':'xx-page'}}).then(function(r){return r.text()}).then(function(t){if(t=='told')document.getElementById('fetch')" + green + "});"
                        + "fetch('/moved').then(function(r){return r.text().then(function(t){if(t=='arrived'&&!r.redirected&&r.url.indexOf('/moved')>0)document.getElementById('hop')" + green + "})});"
                        + "fetch('/posted',{method:'POST',body:'a=b'}).then(function(){},function(){document.getElementById('script')" + green + "});"
                        + "fetch('/put',{method:'PUT',body:'a'}).then(function(){},function(){return fetch('/head',{method:'HEAD'})}).then(function(){},function(){document.getElementById('js')" + green + "});"
                        + "</script>";
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(asks), 400, 1, true), settings);
                Expect.equal(at(shot, "fetch"), GREEN, "a GET the page makes is answered");
                String head = server.heads.getOrDefault("/told.txt", "").toLowerCase(java.util.Locale.ROOT);
                Expect.isFalse(head.contains("x-page") || head.contains("xx-page"), "without the headers the page gave it: " + head);
                Expect.isTrue(head.contains("\nsec-fetch-dest: document") && head.contains("\ncache-control: max-age=0") && head.contains("\naccept: text/html,"),
                        "as the suite asks for anything: " + head);
                Expect.equal(at(shot, "hop"), GREEN, "a redirect is followed for the page, which sees the last response at the address it asked for");
                Expect.isTrue(server.seen.contains("/moved") && server.seen.contains("/moved2") && server.seen.contains("/arrived.txt"), "each step asked for by the suite: " + server.seen);
                Expect.equal(at(shot, "script"), GREEN, "a POST fails for the page");
                Expect.equal(at(shot, "js"), GREEN, "as do a PUT and a HEAD");
                Expect.isFalse(server.seen.contains("/posted") || server.seen.contains("/put") || server.seen.contains("/head"), "and none of them is sent: " + server.seen);
                server.seen.clear();
                String direct = "<!doctype html><body style='margin:0;background:#fff'>" + box("fetch") + "<script>"
                        + "fetch('/arrived.txt').then(function(r){return r.text()}).then(function(t){if(t=='arrived')document.getElementById('fetch')" + green + "})</script>";
                RenderBrowser.Shot second = render(new RenderBrowser.Page(url, html(direct), 400, 1, false), settings);
                Expect.equal(at(second, "fetch"), GREEN, "where a redirect ended is kept at its own address");
                Expect.equal(server.seen.toString(), "[]", "so it is not asked for again");
                String again = "<!doctype html><body style='margin:0;background:#fff'>" + box("hop") + "<script>"
                        + "fetch('/moved').then(function(r){return r.text()}).then(function(t){if(t=='arrived')document.getElementById('hop')" + green + "})</script>";
                RenderBrowser.Shot off = render(new RenderBrowser.Page(url, html(again), 400, 1, false), settings);
                Expect.equal(at(off, "hop"), WHITE, "the redirect itself is not kept: with requests off there is nothing at its address");
                Expect.equal(server.seen.toString(), "[]", "and nothing is sent");
                RenderBrowser.Shot on = render(new RenderBrowser.Page(url, html(again), 400, 1, true), settings);
                Expect.equal(at(on, "hop"), GREEN, "with requests on it is followed again");
                Expect.isTrue(server.seen.contains("/moved") && server.seen.contains("/arrived.txt"), "every step of it: " + server.seen);
            });

            Harness.test("what was fetched for a page before is not fetched again, and is all a page gets with requests off", () -> {
                RenderBrowser.forget();
                String styled = "<!doctype html><html><head><link rel=stylesheet href='/s.css'></head><body style='margin:0;background:#fff'>" + box("css")
                        + "<img src='/i.svg' style='position:absolute;left:0;top:100px'></body></html>";
                server.seen.clear();
                RenderBrowser.Shot off = render(new RenderBrowser.Page(url, html(styled), 400, 1, false), settings);
                Expect.equal(at(off, "css"), WHITE, "nothing is kept to begin with, so with requests off the page is bare");
                RenderBrowser.Shot on = render(new RenderBrowser.Page(url, html(styled), 400, 1, true), settings);
                Expect.equal(at(on, "css"), GREEN, "with requests on its stylesheet is fetched");
                Expect.isTrue(server.seen.contains("/s.css") && server.seen.contains("/i.svg"), "from the server: " + server.seen);
                server.seen.clear();
                RenderBrowser.Shot again = render(new RenderBrowser.Page(server.at("/another/page"), html(styled), 400, 1, true), settings);
                Expect.equal(at(again, "css"), GREEN, "another page that names it has it");
                Expect.equal(at(again, "img"), GREEN, "and the image");
                Expect.equal(server.seen.toString(), "[]", "without the server being asked a second time");
                RenderBrowser.Shot kept = render(new RenderBrowser.Page(url, html(styled), 400, 1, false), settings);
                Expect.equal(at(kept, "css"), GREEN, "with requests off, what was fetched before is still used");
                Expect.equal(server.seen.toString(), "[]", "and nothing is sent");
                RenderBrowser.forget();
                RenderBrowser.Shot bare = render(new RenderBrowser.Page(url, html(styled), 400, 1, false), settings);
                Expect.equal(at(bare, "css"), WHITE, "once it is forgotten the page is bare again");
                Expect.equal(server.seen.toString(), "[]", "and still nothing is sent");
            });

            Harness.test("an https page is drawn from the stored response without a connection", () -> {
                server.seen.clear();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page("https://app.example/a/b", html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 1, false), settings);
                Expect.equal(colour(shot, 200, 150), GREEN, "the page");
                Expect.equal(shot.image.getWidth(), 400, "at the width asked for");
            });

            Harness.test("a redirect's own body is shown, and the page is not sent on", () -> {
                server.seen.clear();
                HttpMessage redirect = new HttpMessage(("HTTP/1.1 302 Found\r\nLocation: " + server.at("/frame") + "\r\nRefresh: 0;url=" + server.at("/frame")
                        + "\r\nContent-Type: text/html\r\n\r\n<meta http-equiv=refresh content='0;url=" + server.at("/frame") + "'>"
                        + "<body style='margin:0;background:rgb(0,0,255)'>").getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, redirect, 400, 1, true), settings);
                Expect.equal(colour(shot, 200, 150), BLUE, "the body the redirect carried");
                Expect.isFalse(server.seen.contains("/frame"), "the page it points to is not opened: " + server.seen);
            });

            Harness.test("the top of a page is drawn, a dense display with more dots", () -> {
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0'><div style='height:3000px;background:rgb(0,128,0)'></div>"), 400, 2, false), settings);
                Expect.equal(shot.image.getWidth(), 800, "two dots to a pixel across");
                Expect.equal(shot.image.getHeight(), 2 * RenderBrowser.HEIGHT, "and down as far as a page is drawn");
                Expect.equal(shot.scale, 2.0, "which the picture says");
                Expect.equal(colour(shot, 200, RenderBrowser.HEIGHT - 10), GREEN, "to its foot");
                RenderBrowser.Shot wide = render(new RenderBrowser.Page(url, html("<body style='margin:0'><div style='width:3000px;height:50px;background:rgb(0,128,0)'></div>"), 400, 1, false), settings);
                Expect.equal(wide.image.getWidth(), 400, "a page wider than the view is drawn at the view's width");
                Expect.equal(wide.image.getHeight(), RenderBrowser.HEIGHT, "and a short one at the same height as any");
            });

            Harness.test("a response the browser would save is refused, and the browser stays up for the next", () -> {
                HttpMessage binary = new HttpMessage("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n\r\n\u0000\u0001\u0002".getBytes(StandardCharsets.ISO_8859_1));
                RenderBrowser.Unavailable why = null;
                try { RenderBrowser.render(new RenderBrowser.Page(url, binary, 400, 1, false), settings); }
                catch (RenderBrowser.Unavailable e) { why = e; }
                Expect.notNull(why, "nothing is drawn");
                Expect.isTrue(why != null && why.page, "for this response's sake, not the browser's");
                Expect.isTrue(RenderBrowser.open(), "the browser is still there");
            });

            Harness.test("a worker runs, and what it asks for goes by the suite or nowhere", () -> {
                server.page("/w.js", "application/javascript", "fetch('/from-worker').then(r=>r.text()).then(t=>postMessage(t),()=>postMessage('failed'));");
                server.page("/from-worker", "text/plain", "rgb(0,128,0)");
                String works = "<body style='margin:0;background:#fff'><div id=w style='position:absolute;left:0;top:0;width:100px;height:40px'></div><script>"
                        + "new Worker('/w.js').onmessage=function(m){document.getElementById('w').style.background=m.data};</script>";
                RenderBrowser.forget();
                server.seen.clear();
                RenderBrowser.Shot off = render(new RenderBrowser.Page(url, html(works), 400, 1, false), settings);
                Expect.equal(colour(off, 20, 20), WHITE, "with requests off there is no worker to run");
                Expect.equal(server.seen.toString(), "[]", "and nothing is sent");
                RenderBrowser.Shot on = render(new RenderBrowser.Page(url, html(works), 400, 1, true), settings);
                Expect.equal(colour(on, 20, 20), GREEN, "with requests on the worker runs, and is answered: " + server.seen);
                Expect.isTrue(server.seen.contains("/w.js") && server.seen.contains("/from-worker"), "by way of the suite: " + server.seen);
            });

            Harness.test("what a script opens outside the page's own requests reaches nothing", () -> {
                String sockets = "<body style='margin:0;background:#fff'><div id=done style='position:absolute;left:0;top:0;width:100px;height:40px'></div>"
                        + "<div id=opened style='position:absolute;left:0;top:50px;width:100px;height:40px'></div><script>"
                        + "try{new WebSocket('ws://127.0.0.1:" + server.port() + "/ws')}catch(e){}"
                        + "try{navigator.sendBeacon('/beacon','x')}catch(e){}"
                        + "try{if(window.open('/popup'))document.getElementById('opened').style.background='rgb(0,128,0)'}catch(e){}"
                        + "try{navigator.serviceWorker.register('/sw.js').catch(function(){})}catch(e){}"
                        + "document.getElementById('done').style.background='rgb(0,128,0)';</script>";
                for (boolean fetch : new boolean[] { false, true }) {
                    RenderBrowser.forget();
                    server.seen.clear();
                    long began = System.currentTimeMillis();
                    RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(sockets), 400, 1, fetch), settings);
                    Expect.equal(colour(shot, 20, 20), GREEN, "the script ran to its end, drawn in " + (System.currentTimeMillis() - began) + " ms with requests " + (fetch ? "on" : "off"));
                    Expect.equal(colour(shot, 20, 70), GREEN, "a window it opens is given to it, as in a browser");
                    for (String never : new String[] { "/ws", "/beacon", "/popup", "/sw.js" })
                        Expect.isFalse(server.seen.contains(never), never + " is not asked for with requests " + (fetch ? "on" : "off") + ": " + server.seen);
                    if (!fetch) Expect.equal(server.seen.toString(), "[]", "with requests off, nothing at all");
                }
            });

            Harness.test("a page that is watched is drawn again as it changes, until it is let go", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                String changing = "<body style='margin:0;background:#fff'><script>"
                        + "document.addEventListener('visibilitychange',function(){fetch('/became-'+document.visibilityState).catch(function(){})});"
                        + "setTimeout(function(){document.body.style.background='rgb(0,128,0)';fetch('/changed').catch(function(){})},1500);"
                        + "setInterval(function(){fetch('/tick').catch(function(){})},100);</script>";
                List<RenderBrowser.Shot> later = Collections.synchronizedList(new ArrayList<>());
                RenderBrowser.Page watched = new RenderBrowser.Page(url, html(changing), 400, 1, true).watch(later::add);
                // Whatever is found wanting, the page is let go: left open it goes on asking through the tests that follow.
                try {
                RenderBrowser.Shot first = render(watched, settings);
                Expect.equal(colour(first, 20, 20), WHITE, "its first picture is of the page as it loaded");
                boolean green = false;
                for (long until = System.currentTimeMillis() + 8_000; !green && System.currentTimeMillis() < until; pause(100))
                    synchronized (later) { for (RenderBrowser.Shot shot : later) green |= colour(shot, 20, 20).equals(GREEN); }
                Expect.isTrue(green, "a later picture shows what its script did since: " + later.size() + " pictures, the page "
                        + (server.seen.contains("/changed") ? "had changed" : "had not yet changed") + " and "
                        + (server.seen.contains("/became-hidden") ? "had been hidden by the browser" : "had not been hidden")
                        + ", after " + server.seen.stream().filter("/tick"::equals).count() + " of its requests");
                Expect.isTrue(server.seen.contains("/tick"), "its scripts go on running, and asking: " + server.seen.size() + " requests");
                RenderBrowser.idleMs = 0;
                RenderBrowser.closeIfIdle();
                Expect.isTrue(RenderBrowser.open(), "the browser is kept open for a page that is looked at");
                watched.cancel();
                pause(700);
                server.seen.clear();
                int pictures = later.size();
                pause(700);
                Expect.equal(server.seen.toString(), "[]", "once let go, the page asks for nothing more");
                Expect.equal(later.size(), pictures, "and no more pictures of it come");
                RenderBrowser.closeIfIdle();
                Expect.isFalse(RenderBrowser.open(), "and the browser is closed when it has been idle");
                } finally {
                    watched.cancel();
                    RenderBrowser.idleMs = 120_000;
                }
            });

            Harness.test("a script that never ends does not take the browser with it", () -> {
                RenderBrowser.loadMs = 1_500;
                RenderBrowser.settleMs = 300;
                RenderBrowser.Shot none = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,128,0)'><script>for(;;){}</script>"), 400, 1, false), settings);
                RenderBrowser.loadMs = 10_000;
                RenderBrowser.settleMs = 3_000;
                Expect.equal(colour(none, 10, 10), WHITE, "a page that never got as far as showing anything is drawn as nothing");
                Expect.isTrue(RenderBrowser.open(), "the browser is still there");
                RenderBrowser.Shot stuck = render(new RenderBrowser.Page(url,
                        html("<body style='margin:0;background:rgb(0,128,0)'><script>setTimeout(function(){for(;;){}},600)</script>"), 400, 1, false), settings);
                Expect.equal(colour(stuck, 10, 10), GREEN, "one that showed something first is drawn as it last was");
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,0,255)'>"), 400, 1, false), settings);
                Expect.equal(colour(shot, 10, 10), BLUE, "and the next page is drawn");
            });

            Harness.test("a page given up on is not drawn", () -> {
                RenderBrowser.Page given = new RenderBrowser.Page(url, response, 400, 1, false);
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
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 1, false), settings);
                Expect.equal(colour(shot, 10, 10), GREEN, "and started again when next needed");
            });

            Harness.test("one request of a page becomes ten at most, and one too large is not asked for twice", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                for (int i = 0; i < 14; i++) server.page("/hop" + i, "302", "/hop" + (i + 1));
                Expect.isNull(RenderBrowser.fetched(server.at("/hop0"), null, null, 0), "an address that only ever sends on comes to nothing");
                Expect.equal(server.seen.size(), 10, "after ten requests, as the reference makes: " + server.seen);
                server.page("/toport", "302", server.at("/arrived.txt"));
                server.page("/arrived.txt", "text/plain", "arrived");
                server.seen.clear();
                Expect.isNull(RenderBrowser.fetched(server.at("/toport"), null, null, server.port()), "a step that leads to the browser's own port is not taken");
                Expect.equal(server.seen.toString(), "[/toport]", "and nothing is sent to it");
                server.page("/tofile", "302", "file:///etc/hostname");
                Expect.isNull(RenderBrowser.fetched(server.at("/tofile"), null, null, 0), "nor is one to an address that is not http");
                server.seen.clear();
                HttpClient.Cancel kept = new HttpClient.Cancel();
                Expect.isTrue(RenderBrowser.fetched(server.at("/arrived.txt"), null, null, 0, kept) != null, "a request that is not ended is answered");
                server.seen.clear();
                HttpClient.Cancel ended = new HttpClient.Cancel();
                ended.cancel();
                Expect.isNull(RenderBrowser.fetched(server.at("/arrived.txt"), null, null, 0, ended), "ended before its connection is open, the request is given up");
                Expect.equal(server.seen.toString(), "[]", "and never sent");
                // Past the suite's own limit for a body, which stands in here for one past what a page is handed.
                server.page("/large", "text/plain", "x".repeat(200_000));
                server.seen.clear();
                opensuite.core.HttpClient.bodyLimitBytes = 1 << 16;
                try {
                    Expect.isNull(RenderBrowser.fetched(server.at("/large"), null, null, 0), "a response too large comes to nothing");
                } finally {
                    opensuite.core.HttpClient.bodyLimitBytes = 0;
                }
                Expect.isTrue(RenderBrowser.tooLarge(RenderBrowser.kept(server.at("/large"))), "and that is what is kept of it");
                String asks = "<body style='margin:0;background:rgb(0,0,255)'><script>fetch('/large').then(function(){document.body.style.background='rgb(0,128,0)'},"
                        + "function(){document.body.style.background='rgb(255,0,0)'})</script>";
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(asks), 400, 1, true), settings);
                Expect.equal(colour(shot, 20, 20), RED, "a page that names it is told it failed");
                Expect.equal(server.seen.toString(), "[/large]", "and it is not asked for again");
                // Small as it arrives, and more than a page is handed once unpacked.
                server.whole.put("/packed", Bytes.concat(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1), gzip(new byte[1 << 20], (RenderBrowser.maxFetched() >> 20) + 1)));
                server.seen.clear();
                for (int i = 0; i < 2; i++) {
                    RenderBrowser.Shot packed = render(new RenderBrowser.Page(url, html(asks.replace("/large", "/packed")), 400, 1, true), settings);
                    Expect.equal(colour(packed, 20, 20), RED, "one that unpacks to too much fails the same way");
                }
                Expect.equal(server.seen.toString(), "[/packed]", "and is asked for once");
                RenderBrowser.forget();
            });

            Harness.test("a page that is let go takes its requests with it, and the next page does not wait behind them", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                server.letGo.set(0);
                StringBuilder slow = new StringBuilder("<body style='margin:0;background:rgb(0,128,0)'>");
                for (int i = 0; i < 8; i++) { server.held.add("/held" + i); slow.append("<img src='/held").append(i).append("'>"); }
                RenderBrowser.loadMs = 1_500;
                RenderBrowser.settleMs = 300;
                try {
                    RenderBrowser.Shot first = render(new RenderBrowser.Page(url, html(slow.toString()), 400, 1, true), settings);
                    Expect.equal(colour(first, 300, 300), GREEN, "a page whose images never come is drawn as far as it got");
                    long began = System.currentTimeMillis();
                    RenderBrowser.Shot next = render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,0,255)'>"), 400, 1, false), settings);
                    long took = System.currentTimeMillis() - began;
                    Expect.equal(colour(next, 20, 20), BLUE, "the next page is drawn");
                    Expect.isTrue(took < 5_000, "without waiting for what the last one asked for: " + took + " ms");
                    int asked = server.seen.size();
                    Expect.isTrue(asked > 0 && asked <= 6, "six of its requests at most were out at once, the rest waiting their turn: " + server.seen);
                    for (long until = System.currentTimeMillis() + 5_000; server.letGo.get() < asked && System.currentTimeMillis() < until; ) pause(100);
                    Expect.equal(server.letGo.get(), asked, "each is given up when the page is let go");
                    pause(300);
                    Expect.equal(server.seen.size(), asked, "and none that was still waiting its turn is sent after");
                } finally {
                    RenderBrowser.loadMs = 10_000;
                    RenderBrowser.settleMs = 3_000;
                    server.held.clear();
                }
            });

            Harness.test("what one page is waiting for does not keep another page's from being fetched", () -> {
                RenderBrowser.forget();
                server.seen.clear();
                server.letGo.set(0);
                server.page("/quick.css", "text/css", "body{background:rgb(0,128,0)}");
                StringBuilder slow = new StringBuilder("<body style='margin:0'>");
                for (int i = 0; i < 8; i++) { server.held.add("/held" + i); slow.append("<img src='/held").append(i).append("'>"); }
                RenderBrowser.loadMs = 1_500;
                RenderBrowser.settleMs = 300;
                RenderBrowser.Page waiting = new RenderBrowser.Page(url, html(slow.toString()), 400, 1, true);
                waiting.watch(shot -> { });
                try {
                    render(waiting, settings);
                    for (long until = System.currentTimeMillis() + 5_000; server.seen.size() < 6 && System.currentTimeMillis() < until; ) pause(50);
                    pause(300);
                    Expect.equal(server.seen.size(), 6, "six of the waiting page's eight requests are out, and no more while none of them ends: " + server.seen);
                    long began = System.currentTimeMillis();
                    RenderBrowser.Shot other = render(new RenderBrowser.Page(url, html("<link rel=stylesheet href='/quick.css'><body>"), 400, 1, true), settings);
                    long took = System.currentTimeMillis() - began;
                    Expect.equal(colour(other, 20, 20), GREEN, "another page's stylesheet is fetched while the first page's images are still out");
                    Expect.isTrue(took < 5_000, "without waiting for them: " + took + " ms");
                    Expect.equal(server.letGo.get(), 0, "and they are left out, the first page still being looked at");
                } finally {
                    waiting.cancel();
                    RenderBrowser.loadMs = 10_000;
                    RenderBrowser.settleMs = 3_000;
                    server.held.clear();
                }
            });

            // Where the browser finds the machine's mail program by its name, one of the test's own stands in for it.
            if (!opensuite.core.Os.WINDOWS && !opensuite.core.Os.MAC) Harness.test("a page that sends itself or a frame to a mailto: address starts no program", () -> {
                java.nio.file.Path dir, started;
                try {
                    dir = java.nio.file.Files.createTempDirectory("opensuite-render-programs");
                    started = dir.resolve("started.txt");
                    for (String name : new String[] { "xdg-email", "xdg-open" }) {
                        java.nio.file.Path program = dir.resolve(name);
                        java.nio.file.Files.writeString(program, "#!/bin/sh\necho \"" + name + " $*\" >> '" + started + "'\n");
                        if (!program.toFile().setExecutable(true)) throw new java.io.IOException("not executable: " + program);
                    }
                } catch (java.io.IOException e) { throw new AssertionError(e); }
                String[] pages = {
                        "<!doctype html><body><iframe src='mailto:frame@app.example'></iframe>",
                        "<!doctype html><meta http-equiv=refresh content='0;url=mailto:page@app.example'><body>",
                        "<!doctype html><body><script>location.href='news:app.example'</script>" };
                // Left as it comes, the browser starts the program: only asked for, since it is the machine's own where the name is not looked up.
                boolean[] ways = Boolean.getBoolean("opensuite.test.startsPrograms") ? new boolean[] { false, true } : new boolean[] { true };
                RenderBrowser.programsFirst = dir.toString();
                try {
                    for (boolean spends : ways) {
                        RenderBrowser.shutdown();
                        RenderBrowser.spends = spends;
                        // With additional requests off, and the first of them again with requests on.
                        for (int i = 0; i <= pages.length; i++) {
                            RenderBrowser.Page shown = new RenderBrowser.Page(url, html(pages[i % pages.length]), 400, 1, i == pages.length);
                            shown.watch(shot -> { });
                            render(shown, settings);
                            pause(1_500);
                            shown.cancel();
                        }
                        boolean any = java.nio.file.Files.exists(started);
                        if (spends) Expect.isFalse(any, "with additional requests off or on, no request is made for such an address, and no program is started for it");
                        else Expect.isTrue(any, "a browser left as it comes starts one");
                        try { java.nio.file.Files.deleteIfExists(started); } catch (java.io.IOException e) { throw new AssertionError(e); }
                    }
                } finally {
                    RenderBrowser.shutdown();
                    RenderBrowser.spends = true;
                    RenderBrowser.programsFirst = null;
                    for (String name : new String[] { "xdg-email", "xdg-open", "started.txt" }) dir.resolve(name).toFile().delete();
                    dir.toFile().delete();
                }
            });

            Harness.test("a browser that does not say it starts no program for a page is not used", () -> {
                RenderBrowser.shutdown();
                // Sent to an address it has nothing to say about, the browser gives no answer.
                RenderBrowser.spendsOn = "about:blank#nothing";
                RenderBrowser.spendMs = 1_000;
                try {
                    String why = null;
                    try { RenderBrowser.render(new RenderBrowser.Page(url, html("<body>"), 400, 1, false), settings); }
                    catch (RenderBrowser.Unavailable e) { why = e.getMessage(); }
                    Expect.equal(why, RenderBrowser.UNSPENT, "no page is drawn, and the view is told why");
                    Expect.isFalse(RenderBrowser.open(), "the browser is closed");
                    long began = System.currentTimeMillis();
                    why = null;
                    try { RenderBrowser.render(new RenderBrowser.Page(url, html("<body>"), 400, 1, false), settings); }
                    catch (RenderBrowser.Unavailable e) { why = e.getMessage(); }
                    Expect.equal(why, RenderBrowser.UNSPENT, "the next page is told the same");
                    Expect.isTrue(System.currentTimeMillis() - began < 500, "without the browser being started for it again");
                } finally {
                    RenderBrowser.spendsOn = RenderBrowser.NOWHERE;
                    RenderBrowser.spendMs = 5_000;
                    RenderBrowser.SILENT.clear();
                    RenderBrowser.shutdown();
                }
                Expect.equal(colour(render(new RenderBrowser.Page(url, html("<body style='margin:0;background:rgb(0,128,0)'>"), 400, 1, false), settings), 20, 20), GREEN,
                        "one that does say so draws the next");
            });

            Harness.test("one page going wrong leaves the browser, and another's page, as they were", () -> {
                java.util.concurrent.atomic.AtomicInteger pictures = new java.util.concurrent.atomic.AtomicInteger(), lost = new java.util.concurrent.atomic.AtomicInteger();
                String changing = "<body style='margin:0'><script>var n=0;setInterval(function(){document.body.style.background=(n++%2)?'#fff':'rgb(0,128,0)'},200)</script>";
                RenderBrowser.Page looked = new RenderBrowser.Page(url, html(changing), 400, 1, false).watch(shot -> pictures.incrementAndGet()).whenLost(own -> { if (!own) lost.incrementAndGet(); });
                try {
                render(looked, settings);
                RenderBrowser.Unavailable why = null;
                try { RenderBrowser.render(new RenderBrowser.Page("no address at all", html("<p>x"), 400, 1, false), settings); }
                catch (RenderBrowser.Unavailable e) { why = e; }
                Expect.isTrue(why != null && why.page, "a page the browser will not open is the one that fails");
                Expect.isTrue(RenderBrowser.open(), "the browser is not closed for it");
                int before = pictures.get();
                pause(1_500);
                Expect.isTrue(pictures.get() > before, "and the page another view is looking at is still drawn as it changes: " + before + " then " + pictures.get());
                Expect.equal(lost.get(), 0, "having lost nothing");
                RenderBrowser.shutdown();
                for (long until = System.currentTimeMillis() + 3_000; lost.get() == 0 && System.currentTimeMillis() < until; ) pause(50);
                pause(200);
                Expect.equal(lost.get(), 1, "when the browser does go, the view is told, once");
                } finally {
                    looked.cancel();
                }
            });

            Harness.test("a page's WebRTC sends nothing from this machine", () -> {
                try (java.net.DatagramSocket heard = new java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())) {
                    java.util.concurrent.atomic.AtomicInteger packets = new java.util.concurrent.atomic.AtomicInteger();
                    Thread listener = new Thread(() -> {
                        byte[] b = new byte[2048];
                        for (;;) {
                            try { heard.receive(new java.net.DatagramPacket(b, b.length)); packets.incrementAndGet(); }
                            catch (IOException closed) { return; }
                        }
                    }, "render-test-udp");
                    listener.setDaemon(true);
                    listener.start();
                    // The page asks a server at an address, not a name, to tell it its own address: a question sent straight from the browser if it is sent at all.
                    String rtc = "<body style='margin:0;background:rgb(0,0,255)'><script>"
                            + "var pc=new RTCPeerConnection({iceServers:[{urls:'stun:127.0.0.1:" + heard.getLocalPort() + "'}]});pc.createDataChannel('x');"
                            + "pc.createOffer().then(function(o){return pc.setLocalDescription(o)}).then(function(){document.body.style.background='rgb(0,128,0)'});</script>";
                    for (boolean fetch : new boolean[] { false, true }) {
                        List<RenderBrowser.Shot> later = Collections.synchronizedList(new ArrayList<>());
                        RenderBrowser.Page calling = new RenderBrowser.Page(url, html(rtc), 400, 1, fetch).watch(later::add);
                        boolean green = colour(render(calling, settings), 20, 20).equals(GREEN);
                        pause(2_500);
                        calling.cancel();
                        synchronized (later) { for (RenderBrowser.Shot shot : later) green |= colour(shot, 20, 20).equals(GREEN); }
                        Expect.isTrue(green, "the page set its connection up, with requests " + (fetch ? "on" : "off"));
                        Expect.equal(packets.get(), 0, "and no packet left for the address it named, with requests " + (fetch ? "on" : "off"));
                    }
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            });

            Harness.test("over the browser's socket, as on Windows, a page cannot reach the socket", () -> {
                RenderBrowser.shutdown();
                RenderBrowser.forget();
                RenderBrowser.viaSocket = true;
                server.seen.clear();
                RenderBrowser.Shot first = render(new RenderBrowser.Page(url, response, 800, 1, false), settings);
                Expect.equal(at(first, "inline"), BLUE, "a page is drawn the same way");
                Expect.equal(server.seen.toString(), "[]", "and with requests off nothing is sent");
                int port = RenderBrowser.ownPort();
                Expect.isTrue(port > 0, "the browser is on its socket");
                String reach = "<body style='margin:0;background:#fff'><img src='/i.svg' style='position:absolute;left:0;top:100px'>"
                        + "<img src='http://127.0.0.1:" + port + "/json/version'><link rel=stylesheet href='http://localhost:" + port + "/json/list'>";
                int refused = RenderBrowser.refusedOwnPort.get();
                RenderBrowser.Shot shot = render(new RenderBrowser.Page(url, html(reach), 800, 1, true), settings);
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

    private static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static RenderBrowser.Shot render(RenderBrowser.Page page, Settings settings) {
        try { return RenderBrowser.render(page, settings); }
        catch (RenderBrowser.Unavailable e) { throw new AssertionError("the browser did not draw the page: " + e.getMessage()); }
    }
}
