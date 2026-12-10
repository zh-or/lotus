package or.lotus.core.nio.http;

import or.lotus.core.nio.LotusByteBuffer;
import or.lotus.core.nio.Session;

/** 如果打开了Response的异步, 必须手动释放, 否则将导致内存泄漏 */
public class HttpSyncResponse implements AutoCloseable {
    protected HttpServer context;
    protected Session session;
    protected LotusByteBuffer buffer;
    protected boolean isEnd = false;
    protected long lastSendData = 0;
    protected volatile boolean isClosed = false;

    public HttpSyncResponse(HttpServer context, Session session) {
        this.context = context;
        this.session = session;
    }

    public synchronized HttpSyncResponse write(String data) {
        checkBuffer();
        buffer.append(data.getBytes(context.getCharset()));
        return this;
    }

    public synchronized HttpSyncResponse write(byte[] data) {
        checkBuffer();
        buffer.append(data);
        return this;
    }

    /**
     * 发送当前缓冲区的数据, 如果当前未写入数据则效果同 syncEnd()
     *
     * @return 是否成功入队, false 表示连接已关闭或发送队列已满
     */
    public synchronized boolean flush() {
        if(isClosed) {
            return false;
        }
        HttpSyncResponse obj = new HttpSyncResponse(context, session);
        boolean hasData = buffer != null && buffer.getCountPosition() > 0;
        if(hasData) {
            obj.buffer = buffer;
            buffer = null;
        } else {
            isEnd = true;
        }
        lastSendData = System.currentTimeMillis();
        if(!session.write(obj)) {
            if(obj.buffer != null) {
                obj.buffer.release();
            }
            return false;
        }
        return true;
    }

    /** 发送结束 */
    public synchronized void syncEnd() {
        if(isClosed) {
            return;
        }
        if(buffer != null && buffer.getCountPosition() > 0) {
            if(!flush()) {
                close();
                return;
            }
        }
        flush();
    }

    public synchronized boolean isClosed() {
        return isClosed;
    }

    private void checkBuffer() {
        if(isClosed) {
            throw new RuntimeException("当前HttpSyncResponse已被关闭");
        }
        if(buffer == null) {
            buffer = (LotusByteBuffer) context.server.pulledByteBuffer();
        }
    }

    @Override
    public synchronized void close() {
        if(buffer != null) {
            buffer.release();
            buffer = null;
        }
        isClosed = true;
    }
}
