package ai.resourcepack.engine.core.serve;

import ai.resourcepack.engine.api.BuiltPack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackHostTest {

    @TempDir
    Path dir;

    private PackHost host;
    private int port;

    @AfterEach
    void tearDown() {
        if (host != null) {
            host.stop();
        }
    }

    private PackHost started() throws IOException {
        host = new PackHost("http://localhost");
        port = host.start(0);
        return host;
    }

    private BuiltPack pack(String bundle, String sha1, String body) throws IOException {
        Path file = dir.resolve(bundle + ".zip");
        Files.writeString(file, body, StandardCharsets.UTF_8);
        return BuiltPack.of(bundle, file, sha1, Files.size(file), 1);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesARegisteredPack() throws Exception {
        PackHost host = started();
        BuiltPack pack = pack("lobby", "abc123", "ZIPBYTES");
        host.register(pack);

        HttpResponse<String> response = get(PackHost.pathFor(pack));

        assertEquals(200, response.statusCode());
        assertEquals("ZIPBYTES", response.body());
        assertEquals("application/zip", response.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("\"abc123\"", response.headers().firstValue("ETag").orElseThrow());
    }

    @Test
    void theHashIsInTheUrl() throws Exception {
        PackHost host = started();

        // A rebuilt bundle gets a new path, so nothing in between can serve a
        // stale body from a URL-keyed cache.
        String before = host.register(pack("lobby", "aaa", "OLD"));
        String after = host.register(pack("lobby", "bbb", "NEW"));

        assertNotEquals(before, after);
        assertTrue(after.contains("bbb"));
        assertEquals("NEW", get(URI.create(after).getPath()).body());
    }

    @Test
    void rebuildingDropsTheOldPath() throws Exception {
        PackHost host = started();
        String before = host.register(pack("lobby", "aaa", "OLD"));
        host.register(pack("lobby", "bbb", "NEW"));

        assertEquals(1, host.size(), "one bundle, one path, not one per build ever made");
        assertEquals(404, get(URI.create(before).getPath()).statusCode());
    }

    @Test
    void theUrlIsBuiltFromThePublicAddress() throws IOException {
        // A server behind a proxy or a NAT cannot work its own address out, so
        // it is told rather than guessed.
        PackHost host = new PackHost("https://play.example.com:8080/");
        this.host = host;
        BuiltPack pack = pack("lobby", "abc", "X");

        assertEquals("https://play.example.com:8080/packs/lobby/abc.zip", host.register(pack));
        assertEquals("https://play.example.com:8080/packs/lobby/abc.zip", host.url("lobby").orElseThrow());
        assertTrue(host.url("nope").isEmpty());
    }

    @Test
    void anUnknownPathIs404() throws Exception {
        started();

        assertEquals(404, get("/packs/lobby/nothing.zip").statusCode());
        assertEquals(404, get("/").statusCode());
    }

    @Test
    void aPackWhoseFileWentAwayIs404RatherThanAnError() throws Exception {
        PackHost host = started();
        BuiltPack pack = pack("lobby", "abc", "X");
        host.register(pack);
        Files.delete(pack.file());

        assertEquals(404, get(PackHost.pathFor(pack)).statusCode());
    }

    @Test
    void headAnswersWithoutABody() throws Exception {
        PackHost host = started();
        BuiltPack pack = pack("lobby", "abc", "ZIPBYTES");
        host.register(pack);

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + PackHost.pathFor(pack)))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("", response.body());
        assertEquals("8", response.headers().firstValue("Content-Length").orElseThrow());
    }

    @Test
    void otherMethodsAreRefused() throws Exception {
        started();

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/packs/a/b.zip"))
                        .POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, response.statusCode());
    }

    @Test
    void stoppingDropsEverything() throws IOException {
        PackHost host = started();
        host.register(pack("lobby", "abc", "X"));

        host.stop();

        assertFalse(host.running());
        assertEquals(0, host.size());
    }

    @Test
    void startingTwiceKeepsTheSamePort() throws IOException {
        PackHost host = started();

        assertEquals(port, host.start(0));
        assertTrue(host.running());
    }

    @Test
    void registeringNothingIsHarmless() throws IOException {
        PackHost host = started();

        assertEquals("", host.register(null));
        assertEquals(0, host.size());
    }

    // ---- limits: a few slow clients must not take the host from everybody ----

    private PackHost startedWith(PackHost.Limits limits) throws IOException {
        host = new PackHost("http://localhost", limits);
        port = host.start(0);
        return host;
    }

    private static String readAll(Socket socket) throws IOException {
        socket.setSoTimeout(5000);
        try (InputStream in = socket.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void clientsThatNeverFinishTheirRequestDoNotStarveTheRest() throws Exception {
        // Two workers, both taken by clients that send one byte and stop.
        PackHost host = startedWith(new PackHost.Limits(2, 8, 10, 5000, 300, 300, 5000, false));
        BuiltPack pack = pack("lobby", "abc", "ZIPBYTES");
        host.register(pack);

        List<Socket> slow = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                Socket socket = new Socket("localhost", port);
                socket.getOutputStream().write('G');
                socket.getOutputStream().flush();
                slow.add(socket);
            }

            HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + PackHost.pathFor(pack)))
                            .timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("ZIPBYTES", response.body());

            // And the slow ones were hung up on rather than waited for.
            for (Socket socket : slow) {
                assertFalse(readAll(socket).startsWith("HTTP/1.1 200"));
            }
        } finally {
            for (Socket socket : slow) {
                socket.close();
            }
        }
    }

    @Test
    void oneAddressCannotHoldEveryConnection() throws Exception {
        startedWith(new PackHost.Limits(4, 8, 2, 5000, 3000, 3000, 5000, false));

        try (Socket first = new Socket("localhost", port);
             Socket second = new Socket("localhost", port);
             Socket third = new Socket("localhost", port)) {
            assertTrue(readAll(third).startsWith("HTTP/1.1 503"));
        }
    }

    @Test
    void anAddressGetsItsConnectionsBackWhenTheyClose() throws Exception {
        PackHost host = startedWith(new PackHost.Limits(4, 8, 1, 5000, 3000, 3000, 5000, false));
        BuiltPack pack = pack("lobby", "abc", "ZIPBYTES");
        host.register(pack);

        for (int i = 0; i < 3; i++) {
            try (Socket socket = new Socket("localhost", port)) {
                socket.getOutputStream().write(("GET " + PackHost.pathFor(pack) + " HTTP/1.1\r\nHost: x\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                String answer = readAll(socket);
                assertTrue(answer.startsWith("HTTP/1.1 200"), answer);
                assertTrue(answer.endsWith("ZIPBYTES"));
            }
            // The slot is given back as the server side finishes, a moment after the client sees the body.
            Thread.sleep(100);
        }
    }

    @Test
    void addressThePlayerCannotReachIsCalledOut() {
        assertTrue(PackHost.addressProblems("http://play.example.com:8181", 8181).isEmpty());
        assertTrue(PackHost.addressProblems("https://packs.example.com", 443).isEmpty());
        // The default, on a server players join from elsewhere.
        assertEquals(1, PackHost.addressProblems("http://127.0.0.1:8181", 8181).size());
        // The port moved and the address did not: both wrong at once.
        assertEquals(2, PackHost.addressProblems("http://127.0.0.1:8181", 25570).size());
        assertEquals(1, PackHost.addressProblems("http://play.example.com:8181", 25570).size());
        assertEquals(1, PackHost.addressProblems("play.example.com:8181", 8181).size());
    }

    @Test
    void aBlankRequestIsABadRequest() throws Exception {
        // A head that is only its blank line split into no lines at all, and
        // the worker threw ArrayIndexOutOfBounds: no answer, and a stack trace
        // in the server log for every such connection from anyone.
        startedWith(new PackHost.Limits(2, 8, 10, 5000, 3000, 3000, 5000, false));
        for (String head : new String[] {"\r\n\r\n", "\n\n", "\r\n\n", "\n\r\n"}) {
            try (Socket socket = new Socket("localhost", port)) {
                socket.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                String answer = readAll(socket);
                assertTrue(answer.startsWith("HTTP/1.1 400"), () -> "for " + head.replace("\r", "\\r")
                        .replace("\n", "\\n") + ": " + answer);
            }
        }
    }

    @Test
    void everyRequestHeadIsAnswered() throws Exception {
        // Seeded: request heads put together from the pieces a client, a
        // scanner or a broken proxy sends. Whatever arrives, the connection
        // gets a status line back, never silence from a worker that threw.
        PackHost host = startedWith(new PackHost.Limits(4, 64, 64, 5000, 2000, 2000, 5000, false));
        BuiltPack pack = pack("lobby", "abc", "ZIPBYTES");
        host.register(pack);
        String[] lines = {"", " ", "GET " + PackHost.pathFor(pack) + " HTTP/1.1", "GET / HTTP/1.1", "HEAD / HTTP/1.0",
                "POST /x HTTP/1.1", "GET  / HTTP/1.1", "GET %zz HTTP/1.1", "GET http://a/b?c HTTP/1.1", "GET",
                "Host: x", "Content-Length: 3", "Content-Length: -1", "Content-Length: 99999999999999999999",
                "content-length:4", ":", "X", "\t"};
        String[] ends = {"\r\n", "\n"};
        Random random = new Random(0x7E57);
        int cases = Integer.getInteger("rpengine.propertyCases", 20_000) / 100;
        for (int n = 0; n < cases; n++) {
            StringBuilder head = new StringBuilder();
            int count = random.nextInt(4);
            for (int i = 0; i < count; i++) {
                head.append(lines[random.nextInt(lines.length)]).append(ends[random.nextInt(ends.length)]);
            }
            head.append(ends[random.nextInt(ends.length)]);
            try (Socket socket = new Socket("localhost", port)) {
                // Enough body for any Content-Length in the pool: one that is
                // never sent is a client hanging up, which is not answered.
                socket.getOutputStream().write((head + "BODY").getBytes(StandardCharsets.ISO_8859_1));
                socket.shutdownOutput();
                String answer = readAll(socket);
                String shown = head.toString().replace("\r", "\\r").replace("\n", "\\n");
                assertTrue(answer.startsWith("HTTP/1.1 "), () -> "no answer to " + shown);
            }
        }
    }

    @Test
    void anAddressNeverHoldsMoreThanItsLimitWhileOthersLetGo() throws Exception {
        // claim() found the address's counter, then a finishing connection
        // dropped that counter from the map at zero, then claim() counted on
        // the orphan. The next claim made a fresh counter, so the address
        // held two of its one connection, and the limit leaked a little more
        // every time the accept thread and a worker met like that.
        host = new PackHost("http://localhost", new PackHost.Limits(2, 8, 1, 5000, 3000, 3000, 5000, false));
        InetAddress address = InetAddress.getByName("192.0.2.7");
        AtomicInteger held = new AtomicInteger();
        AtomicBoolean over = new AtomicBoolean();
        int rounds = Integer.getInteger("rpengine.propertyCases", 20_000) * 10;
        CountDownLatch start = new CountDownLatch(1);
        Runnable churn = () -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                return;
            }
            for (int i = 0; i < rounds && !over.get(); i++) {
                if (host.claim(address)) {
                    if (held.incrementAndGet() > 1) {
                        over.set(true);
                    }
                    held.decrementAndGet();
                    host.release(address);
                }
            }
        };
        Thread a = new Thread(churn);
        Thread b = new Thread(churn);
        a.start();
        b.start();
        start.countDown();
        a.join();
        b.join();
        assertFalse(over.get(), "two connections held at once on a limit of one");
        assertTrue(host.claim(address), "the slot was given back");
    }
}
