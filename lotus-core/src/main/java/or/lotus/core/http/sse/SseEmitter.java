package or.lotus.core.http.sse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * SSE 连接句柄.
 * <p>
 * 由 {@code RestfulResponse.openSse()} 创建. 开启后不能再用普通的 response.write 写数据,
 * 所有事件都必须通过此对象发送.
 * <p>
 * 线程安全: send/complete/abort 可以跨线程调用.
 */
public class SseEmitter {
    private static final int STATE_NEW = 0;
    private static final int STATE_STARTED = 1;
    private static final int STATE_CLOSED = 2;

    private final Object lock = new Object();
    /** start 之前发送的事件先缓存 */
    private final List<byte[]> pending = new ArrayList<>();
    private final List<Runnable> closeCallbacks = new ArrayList<>(1);
    private final List<Consumer<Throwable>> errorCallbacks = new ArrayList<>(1);

    private int state = STATE_NEW;
    private SseTransport transport;
    private int maxPendingEvents = 256;
    private boolean closeFired = false;

    /** 容器在响应头真正写出后调用 */
    public void start(SseTransport transport) {
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                if (transport != null) {
                    try {
                        transport.abort(new IOException("SSE emitter already closed"));
                    } catch (Throwable ignore) {
                    }
                }
                return;
            }
            if (state == STATE_STARTED) {
                return;
            }
            this.transport = transport;
            this.state = STATE_STARTED;
            if (pending.isEmpty()) {
                return;
            }
            // 在锁内按顺序发送 start 之前缓存的事件, 避免与并发 send 交错
            byte[][] snapshot = pending.toArray(new byte[0][]);
            for (byte[] frame : snapshot) {
                if (state == STATE_CLOSED || !writeLocked(frame)) {
                    break;
                }
            }
            pending.clear();
        }
    }

    public boolean send(String data) {
        return sendFrame(SseEvent.builder().data(data).build().encode());
    }

    public boolean send(String event, String data) {
        return sendFrame(SseEvent.builder().event(event).data(data).build().encode());
    }

    public boolean send(SseEvent event) {
        if (event == null) {
            return false;
        }
        return sendFrame(event.encode());
    }

    /** 发送注释, 通常用于心跳 */
    public boolean comment(String text) {
        return sendFrame(SseEvent.builder().comment(text).build().encode());
    }

    public boolean retry(long millis) {
        return sendFrame(SseEvent.builder().retry(millis).build().encode());
    }

    /** 设置客户端重连间隔 */
    public boolean setRetry(long millis) {
        return retry(millis);
    }

    private boolean sendFrame(byte[] frame) {
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                return false;
            }
            if (state == STATE_NEW) {
                if (pending.size() >= maxPendingEvents) {
                    abortLocked(new IOException("SSE pending event queue overflow, max: " + maxPendingEvents));
                    return false;
                }
                pending.add(frame);
                return true;
            }
            return writeLocked(frame);
        }
    }

    private boolean writeLocked(byte[] frame) {
        if (transport == null) {
            return false;
        }
        try {
            if (!transport.write(frame)) {
                abortLocked(new IOException("SSE transport write failed"));
                return false;
            }
            return true;
        } catch (Throwable e) {
            abortLocked(e);
            return false;
        }
    }

    /** 正常完成: 发送结束块并关闭连接 */
    public void complete() {
        SseTransport t;
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                return;
            }
            state = STATE_CLOSED;
            t = transport;
            transport = null;
            pending.clear();
        }
        if (t != null) {
            try {
                t.complete();
            } catch (Throwable e) {
                try {
                    t.abort(e);
                } catch (Throwable ignore) {
                }
            }
        }
        fireClose(null);
    }

    /** 异常完成: 尝试发送一个 error 事件后关闭 */
    public void completeWithError(Throwable error) {
        SseTransport t;
        boolean hadTransport;
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                return;
            }
            hadTransport = state == STATE_STARTED && transport != null;
            if (hadTransport) {
                try {
                    String msg = error == null ? "unknown error" : String.valueOf(error.getMessage());
                    transport.write(SseEvent.builder().event("error").data(msg).build().encode());
                } catch (Throwable ignore) {
                }
            }
            state = STATE_CLOSED;
            t = transport;
            transport = null;
            pending.clear();
        }
        if (t != null) {
            try {
                t.complete();
            } catch (Throwable e) {
                try {
                    t.abort(e);
                } catch (Throwable ignore) {
                }
            }
        }
        fireClose(error);
    }

    /** 容器发现连接已经断开时调用(例如 nio session 关闭, netty channel 关闭) */
    public void onDisconnect() {
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                return;
            }
            state = STATE_CLOSED;
            transport = null;
            pending.clear();
        }
        fireClose(null);
    }

    /** 主动中断连接 */
    public void abort(Throwable cause) {
        SseTransport t;
        synchronized (lock) {
            if (state == STATE_CLOSED) {
                return;
            }
            state = STATE_CLOSED;
            t = transport;
            transport = null;
            pending.clear();
        }
        if (t != null) {
            try {
                t.abort(cause);
            } catch (Throwable ignore) {
            }
        }
        fireClose(cause);
    }

    private void abortLocked(Throwable error) {
        if (state == STATE_CLOSED) {
            return;
        }
        state = STATE_CLOSED;
        SseTransport t = transport;
        transport = null;
        pending.clear();
        if (t != null) {
            try {
                t.abort(error);
            } catch (Throwable ignore) {
            }
        }
        fireClose(error);
    }

    public boolean isClosed() {
        synchronized (lock) {
            return state == STATE_CLOSED;
        }
    }

    public int getMaxPendingEvents() {
        return maxPendingEvents;
    }

    public SseEmitter setMaxPendingEvents(int maxPendingEvents) {
        if (maxPendingEvents <= 0) {
            throw new IllegalArgumentException("maxPendingEvents must be positive");
        }
        this.maxPendingEvents = maxPendingEvents;
        return this;
    }

    /** 连接关闭时回调, 只会执行一次 */
    public SseEmitter onClose(Runnable callback) {
        if (callback == null) {
            return this;
        }
        synchronized (lock) {
            if (closeFired) {
                safeRun(callback);
            } else {
                closeCallbacks.add(callback);
            }
        }
        return this;
    }

    /** 异常关闭时回调, 只会执行一次 */
    public SseEmitter onError(Consumer<Throwable> callback) {
        if (callback == null) {
            return this;
        }
        synchronized (lock) {
            errorCallbacks.add(callback);
        }
        return this;
    }

    private void fireClose(Throwable error) {
        List<Runnable> closes;
        List<Consumer<Throwable>> errors;
        synchronized (lock) {
            if (closeFired) {
                return;
            }
            closeFired = true;
            closes = new ArrayList<>(closeCallbacks);
            errors = new ArrayList<>(errorCallbacks);
            closeCallbacks.clear();
            errorCallbacks.clear();
        }
        if (error != null) {
            for (Consumer<Throwable> callback : errors) {
                try {
                    callback.accept(error);
                } catch (Throwable ignore) {
                }
            }
        }
        for (Runnable callback : closes) {
            safeRun(callback);
        }
    }

    private void safeRun(Runnable callback) {
        try {
            callback.run();
        } catch (Throwable ignore) {
        }
    }
}
