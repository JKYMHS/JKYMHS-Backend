package com.jkymhs.backend.bench;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 외부 API 지연·오류 주입용 HTTP 서버 (측정 전용). 새 의존성 없이 JDK HttpServer로 띄운다.
 * 모든 경로에 같은 지연을 준 뒤 responder가 돌려준 상태 코드와 본문으로 응답한다.
 */
public final class StubHttpServer implements AutoCloseable {

    public record Reply(int status, String contentType, String body) {
        public static Reply json(String body) {
            return new Reply(200, "application/json", body);
        }

        public static Reply error(int status) {
            return new Reply(status, "application/json", "{}");
        }
    }

    private final HttpServer server;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile Duration delay = Duration.ZERO;
    private volatile Function<String, Reply> responder = path -> Reply.json("{}");

    public StubHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            try {
                if (!delay.isZero()) {
                    Thread.sleep(delay);
                }
                String path = exchange.getRequestURI().toString();
                Reply reply = responder.apply(path);
                byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", reply.contentType());
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 클라이언트가 타임아웃으로 먼저 끊은 경우
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public StubHttpServer delay(Duration delay) {
        this.delay = delay;
        return this;
    }

    public StubHttpServer respond(Function<String, Reply> responder) {
        this.responder = responder;
        return this;
    }

    public int calls() {
        return calls.get();
    }

    public void resetCalls() {
        calls.set(0);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
