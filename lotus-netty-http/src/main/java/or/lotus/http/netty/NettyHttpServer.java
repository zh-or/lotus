package or.lotus.http.netty;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.codec.http.websocketx.extensions.compression.WebSocketServerCompressionHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import or.lotus.core.common.Utils;
import or.lotus.core.http.restful.RestfulContext;
import or.lotus.core.http.restful.RestfulRequest;
import or.lotus.core.http.restful.RestfulResponse;
import or.lotus.core.http.restful.support.RestfulUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;

import static io.netty.handler.codec.http.HttpObjectDecoder.DEFAULT_MAX_CHUNK_SIZE;

public class NettyHttpServer extends RestfulContext {

    EventLoopGroup bossGroup = null;
    EventLoopGroup workerGroup = null;
    ServerBootstrap serverBootstrap = null;
    SslContext sslContext = null;
    NettyFileFilter fileFilter = null;
    HashMap<String, NettyWebSocketMessageHandler> webSocketHandlers = new HashMap<>();

    String defaultIndexFile = "index.html";
    List<String> staticPath = new ArrayList<>(3);
    boolean isSupportSymbolicLink = false;

    String wsPathPrefix = null;//ws前缀

    public void setKeyStoreAndEnableSSL(String keystore, String password) throws Exception {
        setKeyStoreAndEnableSSL(keystore, password, KeyStore.getDefaultType());
    }

    /** 使用 JKS / PKCS12 等密钥库启用 SSL */
    public void setKeyStoreAndEnableSSL(String keystore, String password, String keyStoreType) throws Exception {
        char[] pwd = password.toCharArray();
        KeyStore ks = KeyStore.getInstance(keyStoreType);
        try (InputStream in = new FileInputStream(keystore)) {
            ks.load(in, pwd);
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pwd);
        sslContext = SslContextBuilder.forServer(kmf).build();
    }

    /** 使用 PEM 证书链文件和私钥文件启用 SSL */
    public void setPemAndEnableSSL(String certChainFile, String keyFile, String password) throws Exception {
        sslContext = SslContextBuilder.forServer(new File(certChainFile), new File(keyFile), password).build();
    }

    /** 会在调用start方法时向filter内注入bean */
    public void setFileFilter(NettyFileFilter fileFilter) {
        this.fileFilter = fileFilter;
    }

    public void setWsPathPrefix(String wsPathPrefix) {
        this.wsPathPrefix = wsPathPrefix;
    }

    public void addWebSocketMessageHandler(NettyWebSocketMessageHandler webSocketMessageHandler) {
        if(Utils.CheckNull(wsPathPrefix)) {
            throw new RuntimeException("由于netty规则的原因需要设置一个前缀");
        }

        if(!webSocketMessageHandler.getPath().startsWith(wsPathPrefix)) {
            throw new RuntimeException("handler的前缀和 wsPathPrefix 不符");
        }

        //tmpControllers.add(webSocketMessageHandler);
        addBean(webSocketMessageHandler);
        webSocketHandlers.put(webSocketMessageHandler.getPath(), webSocketMessageHandler);
    }

    public void setDefaultIndexFile(String defaultIndexFile) {
        this.defaultIndexFile = defaultIndexFile;
    }

    public void setStaticPath(String staticPath) {
        addStaticPath(staticPath);
    }

    public void addStaticPath(String path) {
        staticPath.add(path);
    }

    public void setSupportSymbolicLink(boolean supportSymbolicLink) {
        isSupportSymbolicLink = supportSymbolicLink;
    }

    @Override
    protected void onStart() throws InterruptedException {
        if(fileFilter != null) {
            try {
                RestfulUtils.injectBeansToObject(this, fileFilter);
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }


        //accept thread group
        bossGroup = new NioEventLoopGroup(Runtime.getRuntime().availableProcessors() + 1);
        //io thread group
        workerGroup = new NioEventLoopGroup();
        serverBootstrap = new ServerBootstrap();
        serverBootstrap.group(bossGroup, workerGroup);
        serverBootstrap.channel(NioServerSocketChannel.class);
        //serverBootstrap.handler(new LoggingHandler(LogLevel.INFO));
        serverBootstrap.childHandler(new ChannelInitializer<SocketChannel>() {
            protected void initChannel(SocketChannel socketChannel) throws Exception {
                ChannelPipeline pipeline = socketChannel.pipeline();
                if (sslContext != null) {
                    pipeline.addLast(sslContext.newHandler(socketChannel.alloc()));
                }
                pipeline.addLast("httpCodec", new HttpServerCodec(maxInitialLineLength, maxHeaderSize, DEFAULT_MAX_CHUNK_SIZE));// HTTP 编解码
                if(isEnableGZIP) {
                    pipeline.addLast("decompressor", new HttpContentDecompressor());// HttpContent 解压缩
                    pipeline.addLast("compressor", new HttpContentCompressor() {// HttpContent 压缩
                        @Override
                        protected Result beginEncode(HttpResponse headers, String acceptEncoding) throws Exception {
                            // SSE 不能被压缩, 否则会缓冲导致客户端无法实时收到事件
                            String contentType = headers.headers().get(HttpHeaderNames.CONTENT_TYPE);
                            if(contentType != null && contentType.startsWith("text/event-stream")) {
                                return null;
                            }
                            return super.beginEncode(headers, acceptEncoding);
                        }
                    });
                }
                pipeline.addLast("aggregator", new HttpObjectAggregator(maxContentLength)); // HTTP 消息聚合

                if(webSocketHandlers.size() > 0) {
                    //pipeline.addLast("websocketDecoder", new WebSocketServerProtocolHandler());//处理websocket请求
                    pipeline.addLast("websocketCompressor", new WebSocketServerCompressionHandler());

                    WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                            .checkStartsWith(true)//只检查url的前面是否匹配, 不然的话不能在url上传参数
                            .allowExtensions(true)
                            .handleCloseFrames(true)
                            //.allowMaskMismatch(false)//mask
                            .websocketPath(wsPathPrefix)
                            .build();

                    //处理websocket请求
                    pipeline.addLast("websocketDecoder-/", new WebSocketServerProtocolHandler(config));
                    //下面这样会导致只支持第一个路径的ws连接
                    /*for(Map.Entry<String, NettyWebSocketMessageHandler> entry : webSocketHandlers.entrySet()) {
                        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                                .checkStartsWith(true)//值检查url的前面是否匹配, 不然的话不能在url上传参数
                                .allowExtensions(true)
                                .handleCloseFrames(true)
                                //.allowMaskMismatch(false)//mask
                                .websocketPath(entry.getValue().getPath())
                                .build();

                        //处理websocket请求
                        pipeline.addLast("websocketDecoder-" + entry.getKey(), new WebSocketServerProtocolHandler(config));
                    }*/
                    pipeline.addLast("websocketHandler", new NettyWebSocketServerHandler(NettyHttpServer.this));//处理websocket请求
                }

                pipeline.addLast("apiHandler", new NettyRequestHandler(NettyHttpServer.this));//处理api 请求
                pipeline.addLast("staticFileHandler", new NettyStaticFileHandler(NettyHttpServer.this));//处理静态文件请求
            }

        });
        serverBootstrap.childOption(ChannelOption.SO_KEEPALIVE, true);
        Channel ch = serverBootstrap.bind(bindAddress).sync().channel();
    }


    /** 处理restful请求 */
    private class NettyRequestHandler extends SimpleChannelInboundHandler<FullHttpRequest> {
        NettyHttpServer context;

        public NettyRequestHandler(NettyHttpServer context) {
            this.context = context;
        }

        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest msg) throws Exception {
            NettyRequest request = new NettyRequest(NettyHttpServer.this, ctx, msg);
            NettyResponse response = new NettyResponse(request);
            request.retain();
            context.dispatch(request, response);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            // 客户端异常断开时(如 SSE 长连接被主动关闭)会触发写失败, 这里安静地关闭连接
            RestfulContext.log.debug("netty 连接异常: {}", cause.toString());
            ctx.close();
        }
    }

    /** 处理websocket请求 */
    private class NettyWebSocketServerHandler  extends SimpleChannelInboundHandler<WebSocketFrame> {
        final AttributeKey<NettyWebSocketSession> SESSION_ATTRIBUTE_KEY = AttributeKey.valueOf(NettyWebSocketSession.class, "WebSocketSession");
        final AttributeKey<WebSocketServerProtocolHandler.HandshakeComplete> HANDSHAKER_ATTR_KEY = AttributeKey.valueOf(WebSocketServerProtocolHandler.HandshakeComplete.class, "HANDSHAKER");
        NettyHttpServer server;

        public NettyWebSocketServerHandler(NettyHttpServer server) {
            this.server = server;
        }

        public void exec(Runnable run) {
            if(server.executorService != null) {
                server.executorService.execute(run);
            } else {
                run.run();
            }
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if(evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                WebSocketServerProtocolHandler.HandshakeComplete info = (WebSocketServerProtocolHandler.HandshakeComplete) evt;
                QueryStringDecoder qsd = new QueryStringDecoder(info.requestUri());

                NettyWebSocketMessageHandler handler = webSocketHandlers.get(qsd.path());
                if(handler == null) {
                    RestfulContext.log.warn("未注册的 WebSocket 路径: {}", qsd.path());
                    ctx.close();
                    return;
                }
                NettyWebSocketSession session = new NettyWebSocketSession(qsd, info.requestHeaders(), handler, ctx);

                ctx.attr(SESSION_ATTRIBUTE_KEY).set(session);

                exec(() -> {
                    try {
                        handler.onConnection(session);
                    } catch (Exception e) {
                        handler.onException(ctx, e);
                    }
                });

            }

        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
            NettyWebSocketSession session = ctx.attr(SESSION_ATTRIBUTE_KEY).get();
            if(session != null) {
                NettyWebSocketMessageHandler handler = session.getHandler();
                if(handler == null) {
                    return;
                }
                exec(() -> {
                    try {
                        handler.onClose(session);
                    } catch (Exception e) {
                        handler.onException(ctx, e);
                    }
                });
            }

        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) throws Exception {

            NettyWebSocketSession session = ctx.attr(SESSION_ATTRIBUTE_KEY).get();
            if(session == null) {
                throw new Exception("错误的连接到了错误的handler:" + frame.toString());
            }
            WebSocketFrame newFrame = frame.retain();

            exec(() -> {
                NettyWebSocketMessageHandler handler = session.getHandler();
                try {
                    if(newFrame instanceof CloseWebSocketFrame) {
                        handler.onClose(session);
                    } else if(newFrame instanceof TextWebSocketFrame) {
                        handler.onMessage(session, ((TextWebSocketFrame) newFrame).text());
                    } else if(newFrame instanceof ContinuationWebSocketFrame) {
                        handler.onContinuationMessage(session, (ContinuationWebSocketFrame) newFrame);
                    } else if(newFrame instanceof BinaryWebSocketFrame) {
                        handler.onBinaryMessage(session, (BinaryWebSocketFrame) newFrame);
                    } else if(newFrame instanceof PingWebSocketFrame) {
                        handler.onPing(session, ((PingWebSocketFrame) newFrame));
                    }
                } catch(Exception e) {
                    handler.onException(ctx, e);
                } finally {
                    frame.release();
                }
            });
        }


        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            ctx.flush();
        }


    }

    private void shutdownGroup(EventLoopGroup group) {
        if(group == null) {
            return;
        }
        boolean inEventLoop = false;
        for(EventExecutor executor : group) {
            if(executor.inEventLoop()) {
                inEventLoop = true;
                break;
            }
        }
        Future<?> future = group.shutdownGracefully();
        if(!inEventLoop) {
            future.syncUninterruptibly();
        }
    }

    @Override
    protected void onStop() {
        try {
            shutdownGroup(bossGroup);
            shutdownGroup(workerGroup);
        } catch (Exception e) {
            RestfulContext.log.error("停止服务器失败:", e);
        }
    }

    @Override
    protected void sendResponse(boolean isHandle, RestfulRequest _request, RestfulResponse _response) {
        NettyRequest request = (NettyRequest) _request;
        NettyResponse response = (NettyResponse) _response;
        // SSE 响应头已经在 openSse() 中发出, 这里只释放请求
        if(response.isSse()) {
            request.release();
            return;
        }
        if(!isHandle) {
            //SimpleChannelInboundHandler 会自动释放如果不增加引用到下一个静态文件处理器就炸了
            //fireChannelRead不会增加引用计数
            request.channel.fireChannelRead(request.rawRequest().retain());
            /*
            //暂时返回404
            *  response.setStatus(RestfulResponseStatus.CLIENT_ERROR_NOT_FOUND);
            try {
                response.write("<html>\n" +
                        "<head><title>404 Not Found</title></head>\n" +
                        "<body>\n" +
                        "<center><h1>404 Not Found</h1></center>\n" +
                        "<hr><center>" + RestfulContext.TAG + "</center>\n" +
                        "</body>\n" +
                        "</html>");
            } catch(Exception e) {}
            * */
        } else if(response.isFileResponse()) {
            NettyStaticFileHandler.sendFile(response.getFile(), request.rawRequest(), response.getResponse(), request.channel, charset);
        } else {
            FullHttpResponse rawResponse = (FullHttpResponse) response.getResponse();
            final boolean keepAlive = HttpUtil.isKeepAlive(rawResponse);
            HttpUtil.setContentLength(rawResponse, rawResponse.content().readableBytes());
            if (keepAlive) {
                rawResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            } else if (rawResponse.protocolVersion().equals(HttpVersion.HTTP_1_0)) {
                rawResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            }
            ChannelFuture flushPromise = request.channel.writeAndFlush(rawResponse);

            if (!keepAlive) {
                flushPromise.addListener(ChannelFutureListener.CLOSE);
            }
        }
        request.release();
    }
}
