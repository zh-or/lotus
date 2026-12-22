package or.lotus.core.nio.http;

import or.lotus.core.http.restful.RestfulResponse;
import or.lotus.core.http.restful.support.RestfulResponseStatus;
import or.lotus.core.http.sse.SseEmitter;
import or.lotus.core.http.sse.SseTransport;
import or.lotus.core.nio.LotusByteBuffer;
import or.lotus.core.nio.Session;
import or.lotus.core.nio.tcp.NioTcpSession;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;

public class HttpResponse extends RestfulResponse {
    protected HttpServer context;
    protected boolean isSendHeader = false;
    protected boolean isOpenSync = false;
    protected LotusByteBuffer writeBuffer;
    protected HttpSyncResponse syncResponse;
    protected Session session;
    protected long[][] range = null;
    protected String boundary = null;
    /** 协议错误标记: 只输出最小响应头(无 body)并关闭连接 */
    protected boolean protocolError = false;


    public HttpResponse(HttpServer context, Session session) {
        this(context, session, RestfulResponseStatus.SUCCESS_OK);
    }

    public HttpResponse(HttpServer context, Session session, RestfulResponseStatus status) {
        super(context);
        this.context = context;
        this.session = session;
        this.status = status;
    }

    /** 开启异步发送, 异步发送必须调用 HttpSyncResponse.flush() 方法才会发送数据 */
    public synchronized HttpSyncResponse openSync() {
        if(file != null) {
            throw new RuntimeException("发送文件不支持再异步!");
        }
        if(syncResponse != null) {
            return syncResponse;
        }
        isOpenSync = true;
        //headers.put("Content-Encoding", "gzip");
        headers.put(HttpHeaderNames.TRANSFER_ENCODING, "chunked");
        syncResponse = new HttpSyncResponse(context, session);
        if(writeBuffer != null) {
            //buffer转移到异步response中
            syncResponse.buffer = writeBuffer;
            writeBuffer = null;
        }
        //统一在HttpServer.sendResponse 中发送response
        //request.session.write(this);
        return syncResponse;
    }

    public boolean isOpenSync() {
        return isOpenSync;
    }

    /**
     * 开启 SSE(Server-Sent Events) 响应.
     * <p>
     * 调用后立即写出 HTTP 响应头, 之后必须通过返回的 {@link SseEmitter} 发送事件,
     * 不能再使用普通的 write 方法.
     */
    public synchronized SseEmitter openSse() {
        if(sseEmitter != null) {
            return sseEmitter;
        }
        if(isOpenSync) {
            throw new IllegalStateException("已启用异步发送, 不能开启SSE");
        }
        if(writeBuffer != null && writeBuffer.getCountPosition() > 0) {
            throw new IllegalStateException("已经写入数据, 不能开启SSE");
        }

        SseEmitter emitter = initSseEmitter();
        // 进入 chunked 模式, 并移除 Content-Length
        HttpSyncResponse sync = openSync();
        removeHeader(HttpHeaderNames.CONTENT_LENGTH);
        // 只构建一次响应头, 并保证 header 先于事件入队
        if(headerStr == null) {
            buildHeader(null);
        }
        if(!session.write(this)) {
            // 响应头都没能入队, 连接已不可用于 SSE: 立即释放异步缓冲并关闭连接, 避免留到空闲超时才回收
            try {
                sync.close();
            } catch (Throwable ignore) {
            }
            emitter.abort(new IOException("发送SSE响应头失败"));
            if(!session.isClosed()) {
                session.closeNow();
            }
            throw new RuntimeException("发送SSE响应头失败");
        }

        // SSE 连接使用独立的空闲时间, nio 容器会在空闲时发送心跳而不是关闭连接
        if(context.getSseIdleTime() > 0) {
            session.setIdleTime(context.getSseIdleTime());
        }

        emitter.start(new HttpSseTransport(sync, session));
        return emitter;
    }

    @Override
    public void flush() throws IOException {}

    @Override
    public void close() {
        if(writeBuffer != null) {
            writeBuffer.release();
            writeBuffer = null;
        }
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        checkBuffer();
        writeBuffer.append(str.substring(off, off + len).getBytes(charset));
    }

    @Override
    public void write(int c) throws IOException {
        checkBuffer();
        writeBuffer.append(String.valueOf((char) c).getBytes(charset));
    }

    @Override
    public void write(char[] cBuf, int off, int len) throws IOException {

        checkBuffer();
        writeBuffer.append(String.valueOf(cBuf, off, len).getBytes(charset));
    }

    @Override
    public HttpResponse write(byte[] data) {
        checkBuffer();
        writeBuffer.append(data);
        return this;
    }

    @Override
    public HttpResponse clearWrite() {
        if(writeBuffer != null) {
            writeBuffer.clear();
        }
        return this;
    }

    private void checkBuffer() {
        if(isOpenSync) {
            throw new RuntimeException("启用异步返回后, 请使用 HttpSyncResponse 发送数据");
        }
        if(writeBuffer == null) {
            writeBuffer = (LotusByteBuffer) context.server.pulledByteBuffer();
        }
    }

    public boolean isProtocolError() {
        return protocolError;
    }

    /** 标记为协议错误, 只返回最小错误响应并关闭连接 */
    public HttpResponse setProtocolError(RestfulResponseStatus status) {
        this.status = status;
        this.protocolError = true;
        this.range = null;
        removeHeader(HttpHeaderNames.ACCEPT_RANGES);
        setHeader(HttpHeaderNames.CONNECTION, "close");
        return this;
    }

    protected String headerStr = null;

    protected byte[] getHeaderBytes() {
        if(headerStr == null) {
            buildHeader(null);
        }
        return headerStr.getBytes(context.getCharset());
    }

    public void buildHeader(HttpRequest request) {

        getFileLength();
        boolean rangeApplied = false;
        /*正常的文件范围请求, 并且范围正常*/
        if(!protocolError &&
            status == RestfulResponseStatus.SUCCESS_PARTIAL_CONTENT &&
            range != null && range.length > 0 && isFileResponse()
        ) {

            if(range.length == 1) {
                rangeApplied = applySingleRangeHeader();
            } else {
                //多个范围在编码的地方处理
                //在这里检查参数是否正确
                rangeApplied = true;
                for(long[] range : range) {
                    if(range[0] < 0 || range[0] > range[1] || range[0] >= fileLength || range[1] > fileLength - 1) {
                        setProtocolError(RestfulResponseStatus.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE);
                        rangeApplied = false;
                        break;
                    }
                }
            }
        }

        if(protocolError) {
            applyProtocolErrorHeader();
        } else if(!rangeApplied) {
            // 异步(chunked)模式由 Transfer-Encoding: chunked 决定长度, 不能同时输出 Content-Length
            if(!isOpenSync) {
                headers.put(
                        HttpHeaderNames.CONTENT_LENGTH,
                        isFileResponse() ?
                                String.valueOf(fileLength) :
                                String.valueOf(writeBuffer == null ? 0 : writeBuffer.getCountPosition())
                );
            }
        }

        StringBuilder sb = new StringBuilder(context.getMaxHeaderSize());
        sb.append(status.line());
        Iterator<Map.Entry<String, String>> it = headers.entrySet().iterator();
        while(it.hasNext()){
            Map.Entry<String, String> item = it.next();
            sb.append(item.getKey());
            sb.append(": ");
            sb.append(item.getValue());
            sb.append("\r\n");
        }
        sb.append("\r\n");
        headerStr = sb.toString();
    }

    /** 应用单区间响应头, 区间不合法时标记协议错误并返回 false */
    private boolean applySingleRangeHeader() {
        StringBuilder sb = new StringBuilder(1024);
        //                     起始-结束/文件总大小
        //Content-Range: bytes 900-999/1000
        //根据规范 如果范围超出文件大小则应返回文件实际内容
        /*
Range: <unit>=<range-start>-
Range: <unit>=<range-start>-<range-end>
Range: <unit>=<range-start>-<range-end>, …, <range-startN>-<range-endN>
Range: <unit>=-<suffix-length>
*/
        if(range[0][0] == -1) {
            if(range[0][1] <= 0 || range[0][1] >= fileLength) {
                setProtocolError(RestfulResponseStatus.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE);
                return false;
            }

            sb.append("bytes ")
                    .append(fileLength - range[0][1])
                    .append('-')
                    .append(fileLength - 1)
                    .append('/')
                    .append(fileLength);

            headers.put(HttpHeaderNames.CONTENT_LENGTH, String.valueOf(range[0][1]));
        } else if(range[0][1] == -1) {

            if(range[0][0] < 0 || range[0][0] >= fileLength) {
                setProtocolError(RestfulResponseStatus.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE);
                return false;
            }
            sb.append("bytes ")
                    .append(range[0][0])
                    .append('-')
                    .append(fileLength - 1)
                    .append('/')
                    .append(fileLength);
            headers.put(HttpHeaderNames.CONTENT_LENGTH, String.valueOf(fileLength - range[0][0]));
        } else {
            long len = (range[0][1] - range[0][0]) + 1;
            if(range[0][0] > range[0][1] || len <= 0 || range[0][0] >= fileLength) {
                setProtocolError(RestfulResponseStatus.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE);
                return false;
            }
            if(range[0][1] > fileLength - 1) {
                range[0][1] = fileLength - 1;
            }

            sb.append("bytes ")
                    .append(range[0][0])
                    .append('-')
                    .append(range[0][1])
                    .append('/')
                    .append(fileLength);
            headers.put(HttpHeaderNames.CONTENT_LENGTH, String.valueOf(range[0][1] - range[0][0] + 1));
        }

        headers.put(HttpHeaderNames.CONTENT_RANGE,  sb.toString());
        return true;
    }

    /** 协议错误统一返回最小响应头, 不带响应体 */
    private void applyProtocolErrorHeader() {
        headers.remove(HttpHeaderNames.ACCEPT_RANGES);
        headers.remove(HttpHeaderNames.CONTENT_TYPE);
        headers.remove(HttpHeaderNames.LAST_MODIFIED);
        headers.remove(HttpHeaderNames.CACHE_CONTROL);
        headers.remove(HttpHeaderNames.CONTENT_RANGE);
        headers.put(HttpHeaderNames.CONTENT_LENGTH, "0");
        headers.put(HttpHeaderNames.CONNECTION, "close");
        if(status == RestfulResponseStatus.CLIENT_ERROR_REQUESTED_RANGE_NOT_SATISFIABLE
                && isFileResponse() && fileLength > 0) {
            headers.put(HttpHeaderNames.CONTENT_RANGE, "bytes */" + fileLength);
        }
    }

    /** NIO 的 SSE 传输实现 */
    private static final class HttpSseTransport implements SseTransport {
        private final HttpSyncResponse sync;
        private final Session session;

        private HttpSseTransport(HttpSyncResponse sync, Session session) {
            this.sync = sync;
            this.session = session;
        }

        @Override
        public boolean write(byte[] frame) {
            if(session.isClosed() || sync.isClosed()) {
                return false;
            }
            try {
                sync.write(frame);
                return sync.flush();
            } catch (Throwable e) {
                return false;
            }
        }

        @Override
        public void complete() {
            try {
                sync.syncEnd();
            } finally {
                try {
                    sync.close();
                } catch (Throwable ignore) {
                }
            }
            if(session instanceof NioTcpSession) {
                ((NioTcpSession) session).closeOnFlush();
            } else if(!session.isClosed()) {
                session.closeNow();
            }
        }

        @Override
        public void abort(Throwable cause) {
            try {
                sync.close();
            } catch (Throwable ignore) {
            }
            if(!session.isClosed()) {
                session.closeNow();
            }
        }
    }
}
