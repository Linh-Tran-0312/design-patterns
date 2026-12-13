package com.truckerpath.fleet.service.agent.impl;

import com.truckerpath.clauderouter.client.signing.RouterCredential;
import com.truckerpath.fleet.service.agent.RouterAttach;
import com.truckerpath.fleet.service.agent.RouterEventStreamClient;
import com.truckerpath.fleet.service.agent.RouterEventStreamClient.RouterStreamException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

/**
 * Forwards the router's event stream to the browser, following truckloads-api-v2's
 * {@code ClaudeSessionStreamServiceImpl}.
 *
 * <p>The bytes are passed through untouched. The router sends {@code : keepalive} comment frames
 * to keep every proxy's idle clock from expiring; re-framing events (e.g. through
 * {@code SseEmitter}) drops them, and the stream then dies behind nginx on any quiet stretch over
 * a minute.
 *
 * <p>One virtual thread per live stream, capped by a semaphore: past the cap a turn is refused
 * with an error event instead of queued.
 */
@Slf4j
@Component
public class NavProAgentStreamForwarder {

  private static final int CHUNK_CHARS = 8 * 1024;
  /** Largest single event held while waiting for its end. */
  private static final int MAX_FRAME_CHARS = 2 * 1024 * 1024;
  /** Re-attaches after an opened stream broke; covers a dropped hop, not a router outage. */
  private static final int MAX_REATTACHES = 3;
  private static final long REATTACH_BACKOFF_MS = 300L;
  /** The router keepalives every 15s, so less silence than this is not a signal. */
  private static final long MIN_IDLE_TIMEOUT_MS = 20_000L;
  private static final MediaType TEXT_UTF8 = new MediaType(MediaType.TEXT_PLAIN,
      StandardCharsets.UTF_8);

  static final String CAPACITY_ERROR_CODE = "navpro_agent_capacity";
  static final String CAPACITY_MESSAGE =
      "Too many active NavPro Agent chats right now. Please try again shortly.";
  static final String STREAM_ERROR_CODE = "navpro_agent_stream_failed";
  static final String INTERRUPTED_MESSAGE =
      "The reply was interrupted. Please reopen the conversation.";
  static final String TOO_LARGE_MESSAGE = "The reply could not be shown. Please try again.";
  static final String UNREACHABLE_MESSAGE =
      "Unable to reach the assistant right now. Please try again.";

  @Autowired
  private RouterEventStreamClient streamClient;

  /** Live streams this pod carries at once. */
  @Value("${fleet.navpro.agent.stream.max-concurrent:200}")
  private int maxConcurrent;

  /** Drop the upstream and re-attach after this much silence from the router. */
  @Value("${fleet.navpro.agent.stream.idle-timeout-ms:60000}")
  private long idleTimeoutMs;

  /** Backstop on one response's life, for a turn that never ends. */
  @Value("${fleet.navpro.agent.stream.max-duration-ms:7200000}")
  private long maxDurationMs;

  private volatile Semaphore slots;

  private final ExecutorService pipes = Executors.newThreadPerTaskExecutor(
      Thread.ofVirtual().name("navpro-agent-stream-", 0).factory());

  private final ScheduledExecutorService watchdogs = Executors.newScheduledThreadPool(1, r -> {
    Thread t = new Thread(r, "navpro-agent-stream-watchdog");
    t.setDaemon(true);
    return t;
  });

  /** A new response for one turn. */
  public NavProAgentStreamEmitter newEmitter() {
    return new NavProAgentStreamEmitter(maxDurationMs);
  }

  /**
   * Starts forwarding on a virtual thread and returns at once.
   *
   * @param preamble a frame written before the router's events, or null
   */
  public void start(NavProAgentStreamEmitter emitter, RouterAttach attach,
      RouterCredential credential, String preamble) {
    Semaphore permits = permits();
    if (!permits.tryAcquire()) {
      log.warn("[NavProAgentChat] refusing stream, {} already open, userId={}, sessionId={}",
          maxConcurrent, attach.userId(), attach.sessionId());
      fail(emitter, CAPACITY_ERROR_CODE, CAPACITY_MESSAGE);
      return;
    }
    Pipe pipe = new Pipe(emitter, attach, credential, preamble, permits);
    emitter.onCompletion(pipe::stop);
    emitter.onTimeout(pipe::stop);
    emitter.onError(e -> pipe.stop());
    try {
      pipes.execute(pipe);
    } catch (RuntimeException e) {
      // Nothing will run, so nothing else releases the permit or closes the response.
      pipe.stop();
      permits.release();
      fail(emitter, STREAM_ERROR_CODE, UNREACHABLE_MESSAGE);
    }
  }

  /** Ends the turn with an error event, then closes the response. */
  static void fail(ResponseBodyEmitter emitter, String errorCode, String message) {
    try {
      emitter.send(SseFrames.error(errorCode, message), TEXT_UTF8);
    } catch (Exception e) {
      log.debug("[NavProAgentChat] could not report stream failure: {}", e.getMessage());
    }
    try {
      emitter.complete();
    } catch (Exception ignored) {
      // Client already gone.
    }
  }

  /** Built on first use: {@code maxConcurrent} is still 0 while the constructor runs. */
  private Semaphore permits() {
    Semaphore existing = slots;
    if (existing != null) {
      return existing;
    }
    synchronized (this) {
      if (slots == null) {
        slots = new Semaphore(Math.max(1, maxConcurrent));
      }
      return slots;
    }
  }

  private long effectiveIdleTimeoutMs() {
    if (idleTimeoutMs < MIN_IDLE_TIMEOUT_MS) {
      log.warn("[NavProAgentChat] fleet.navpro.agent.stream.idle-timeout-ms ({}) is below {}ms "
          + "and would cut healthy turns between keepalives; using the floor", idleTimeoutMs,
          MIN_IDLE_TIMEOUT_MS);
      return MIN_IDLE_TIMEOUT_MS;
    }
    return idleTimeoutMs;
  }

  @PreDestroy
  void shutdown() {
    watchdogs.shutdownNow();
    pipes.shutdownNow();
  }

  /** Moves text from the router to the browser, tracking the cursor to resume a broken upstream. */
  private final class Pipe implements Runnable {

    private final NavProAgentStreamEmitter emitter;
    private final RouterCredential credential;
    private final String preamble;
    private final Semaphore permits;
    /** Id of the last event the browser received, or -1. */
    private long lastId = -1L;

    private RouterAttach attach;
    private long written;
    private volatile boolean stopped;
    private volatile long lastActivityMs = System.currentTimeMillis();
    private volatile InputStream upstream;

    private Pipe(NavProAgentStreamEmitter emitter, RouterAttach attach,
        RouterCredential credential, String preamble, Semaphore permits) {
      this.emitter = emitter;
      this.attach = attach;
      this.credential = credential;
      this.preamble = preamble;
      this.permits = permits;
    }

    void stop() {
      stopped = true;
      closeUpstream();
    }

    @Override
    public void run() {
      long idleLimit = effectiveIdleTimeoutMs();
      ScheduledFuture<?> watchdog = watchdogs.scheduleAtFixedRate(() -> checkIdle(idleLimit),
          idleLimit, idleLimit / 2, TimeUnit.MILLISECONDS);
      try {
        if (preamble != null && !write(preamble)) {
          return;
        }
        for (int attempt = 0; attempt <= MAX_REATTACHES && !stopped; attempt++) {
          if (attempt > 0) {
            log.info("[NavProAgentChat] re-attaching, sessionId={}, fromSeq={}, attempt={}",
                attach.sessionId(), attach.fromSeq(), attempt);
            if (!sleep(REATTACH_BACKOFF_MS)) {
              return;
            }
          }
          if (forwardOnce()) {
            return;
          }
        }
        if (!stopped) {
          log.warn("[NavProAgentChat] giving up after {} re-attaches, sessionId={}, fromSeq={}",
              MAX_REATTACHES, attach.sessionId(), attach.fromSeq());
          write(SseFrames.error(STREAM_ERROR_CODE, INTERRUPTED_MESSAGE));
        }
      } catch (Exception e) {
        // Virtual threads have no handler that logs; without this the failure leaves no trace.
        log.error("[NavProAgentChat] stream failed unexpectedly, sessionId={}, written={}",
            attach.sessionId(), written, e);
      } finally {
        watchdog.cancel(false);
        stop();
        permits.release();
        try {
          emitter.complete();
        } catch (Exception ignored) {
          // Client already gone.
        }
      }
    }

    /**
     * One attach, forwarded until it ends.
     *
     * @return true when done (turn over, client gone, or refused); false to re-attach
     */
    private boolean forwardOnce() {
      InputStream in;
      try {
        in = streamClient.open(attach, credential.token());
      } catch (RouterStreamException | IllegalStateException e) {
        log.warn("[NavProAgentChat] attach failed, sessionId={}, fromSeq={}: {}",
            attach.sessionId(), attach.fromSeq(), e.getMessage());
        // Before anything was delivered the turn has nothing to resume; report it once.
        if (lastId < 0) {
          write(SseFrames.error(STREAM_ERROR_CODE, UNREACHABLE_MESSAGE));
          return true;
        }
        return false;
      }

      upstream = in;
      touch();
      try {
        return copy(in);
      } catch (SseFrameSplitter.FrameTooLargeException e) {
        log.error("[NavProAgentChat] {}, sessionId={}", e.getMessage(), attach.sessionId());
        write(SseFrames.error(STREAM_ERROR_CODE, TOO_LARGE_MESSAGE));
        return true;
      } catch (Exception e) {
        if (stopped) {
          return true;
        }
        log.info("[NavProAgentChat] upstream broke, sessionId={}, lastId={}: {}",
            attach.sessionId(), lastId, e.getMessage());
        // The half-received frame is dropped with this attach's splitter.
        if (lastId >= 0) {
          attach = attach.resumeAfter(lastId);
        }
        return false;
      } finally {
        closeUpstream();
      }
    }

    /**
     * Forwards whole frames until the router closes (after the turn's terminal event) or the
     * client leaves. A Reader keeps multi-byte characters intact across chunk boundaries. A frame
     * whose id was already delivered (a replay after re-attach) is skipped; frames without an id
     * pass through and leave the cursor alone.
     */
    private boolean copy(InputStream in) throws IOException {
      Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
      SseFrameSplitter splitter = new SseFrameSplitter(MAX_FRAME_CHARS);
      char[] buffer = new char[CHUNK_CHARS];
      while (!stopped) {
        int read = reader.read(buffer);
        if (read < 0) {
          return true;
        }
        touch();
        for (String frame : splitter.feed(buffer, read)) {
          Long id = SseFrameSplitter.idOf(frame);
          if (id != null && id <= lastId) {
            continue;
          }
          if (!write(frame)) {
            return true;
          }
          if (id != null) {
            lastId = id;
          }
        }
      }
      return true;
    }

    /** @return false when the client is gone */
    private boolean write(String chunk) {
      try {
        emitter.send(chunk, TEXT_UTF8);
        written += chunk.length();
        return true;
      } catch (Exception e) {
        stopped = true;
        if (written == 0) {
          log.warn("[NavProAgentChat] first write failed, sessionId={}", attach.sessionId(), e);
        } else {
          log.info("[NavProAgentChat] browser left after {} chars, sessionId={}", written,
              attach.sessionId());
        }
        return false;
      }
    }

    private void checkIdle(long idleLimit) {
      if (stopped || System.currentTimeMillis() - lastActivityMs < idleLimit) {
        return;
      }
      // Keepalives arrive on a timer, so this silence means a stuck hop. Closing the socket
      // unblocks the read, and the loop re-attaches at the cursor.
      log.info("[NavProAgentChat] no data from router in {}ms, re-attaching, sessionId={}",
          idleLimit, attach.sessionId());
      closeUpstream();
    }

    private void touch() {
      lastActivityMs = System.currentTimeMillis();
    }

    private void closeUpstream() {
      InputStream in = upstream;
      upstream = null;
      if (in != null) {
        try {
          in.close();
        } catch (Exception ignored) {
          // Already closed.
        }
      }
    }

    private boolean sleep(long ms) {
      try {
        Thread.sleep(ms);
        return !stopped;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }
}
