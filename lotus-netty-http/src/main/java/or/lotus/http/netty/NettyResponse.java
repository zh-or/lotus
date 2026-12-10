package or.lotus.http.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.*;
import or.lotus.core.http.restful.RestfulResponse;
import or.lotus.core.http.sse.SseEmitter;
import or.lotus.core.http.sse.SseTransport;

import java.io.*;
import java.util.Map;

import static java.lang.Character.*;

public class NettyResponse extends RestfulResponse {
    NettyRequest request;
    private HttpResponse response = null;
    public NettyResponse(NettyRequest request) {
        super(request.getContext());
        this.request = request;
    }

    public HttpResponse getResponse() {
        if(isSse()) {
            throw new IllegalStateException("SSE响应不能使用getResponse()");
        }
        if(response == null) {
            if(isFileResponse()) {
                response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
            } else {
                response = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1,
                        HttpResponseStatus.valueOf(status.code()),
                        bodyBuffer == null ? Unpooled.EMPTY_BUFFER : bodyBuffer
                );
            }
        }
        HttpHeaders nh = response.headers();
        for(Map.Entry<String, String> entry : headers.entrySet()) {
            nh.set(entry.getKey(), entry.getValue());
        }

        return response;
    }

    private ByteBuf bodyBuffer;
    private ByteBuf getBuffer() {
        if(isSse()) {
            throw new IllegalStateException("SSE响应请使用 SseEmitter 发送数据");
        }
        if(bodyBuffer == null) {
            bodyBuffer = request.channel.alloc().heapBuffer(request.getContext().getBufferSize());
        }
        return bodyBuffer;
    }

    /**
     * 开启 SSE 响应: 立即写出 HTTP 响应头, 之后通过返回的 SseEmitter 发送事件.
     */
    public synchronized SseEmitter openSse() {
        if(sseEmitter != null) {
            return sseEmitter;
        }
        if(bodyBuffer != null && bodyBuffer.isReadable()) {
            throw new IllegalStateException("已经写入数据, 不能开启SSE");
        }

        SseEmitter emitter = initSseEmitter();
        Channel channel = request.channel.channel();
        if(!channel.isActive()) {
            emitter.abort(new IOException("连接已关闭"));
            throw new RuntimeException("连接已关闭, 无法开启SSE");
        }

        DefaultHttpResponse rawResponse = new DefaultHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(status.code())
        );
        HttpHeaders nh = rawResponse.headers();
        for(Map.Entry<String, String> entry : headers.entrySet()) {
            nh.set(entry.getKey(), entry.getValue());
        }
        // 使用 chunked 输出, 不设置 Content-Length
        HttpUtil.setTransferEncodingChunked(rawResponse, true);
        request.channel.writeAndFlush(rawResponse);

        channel.closeFuture().addListener(future -> emitter.onDisconnect());
        emitter.start(new NettySseTransport(request.channel));
        return emitter;
    }

    private static final class NettySseTransport implements SseTransport {
        private final ChannelHandlerContext ctx;
        private final Channel channel;

        private NettySseTransport(ChannelHandlerContext ctx) {
            this.ctx = ctx;
            this.channel = ctx.channel();
        }

        @Override
        public boolean write(byte[] frame) {
            if(!channel.isActive()) {
                return false;
            }
            ByteBuf buf = Unpooled.wrappedBuffer(frame);
            try {
                ctx.writeAndFlush(new DefaultHttpContent(buf));
                return true;
            } catch (Throwable e) {
                // 同步写入失败时需要自行释放, 否则会泄漏
                if(buf.refCnt() > 0) {
                    buf.release();
                }
                return false;
            }
        }

        @Override
        public void complete() {
            if(!channel.isActive()) {
                return;
            }
            ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void abort(Throwable cause) {
            channel.close();
        }
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        getBuffer();
        bodyBuffer.writeCharSequence(str.subSequence(off, off + len), charset);
    }


    @Override
    public void write(int c) throws IOException {
        getBuffer();

        bodyBuffer.writeCharSequence(String.valueOf((char) c), charset);
    }

    @Override
    public RestfulResponse write(byte[] data) {
        getBuffer();
        bodyBuffer.writeBytes(data);
        return this;
    }

    @Override
    public RestfulResponse clearWrite() {
        if(bodyBuffer != null) {
            bodyBuffer.clear();
        }
        return this;
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        getBuffer();
        int max = off + len;
        for(int i = off; i < max; i ++ ) {
            bodyBuffer.writeByte(cbuf[i]);
        }
    }

    @Override
    public void flush() throws IOException {
        request.channel.flush();
    }

    @Override
    public void close() throws IOException {
        request.channel.close();
    }

}
