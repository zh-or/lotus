package or.lotus.core.nio.tcp;


import or.lotus.core.common.Utils;
import or.lotus.core.nio.NioContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Iterator;

public class NioTcpServer extends NioContext {
    public static final Logger log = LoggerFactory.getLogger(NioTcpServer.class);

    protected ServerSocketChannel serverSocketChannel;
    protected NioTcpIoProcess[] ioProcesses;
    protected NioTcpAcceptor acceptor;
    protected int socketSoTimeout = 3000;//设置 Socket 读取操作的超时时间（SO_TIMEOUT）
    protected boolean tcpNoDelay = false;
    protected boolean enableSSL = false;
    protected SSLContext sslContext = null;

    public NioTcpServer() {
        this(1024 * 3, 4 * 1024, false);
    }

    public NioTcpServer(int cacheBufferSize, int bufferCapacity, boolean useDirectBuffer) {
        super(cacheBufferSize, bufferCapacity, useDirectBuffer);
    }

    /***
     * 创建一个TCP服务端
     * @param cacheBufferSize ByteBuffer缓存数量
     * @param bufferCapacity 单个ByteBuffer 最小大小
     * @param ioThreadTotal io线程数量
     * @param useDirectBuffer 是否使用直接内存
     */
    public NioTcpServer(int cacheBufferSize, int bufferCapacity, boolean useDirectBuffer, int ioThreadTotal) {
        super(cacheBufferSize, bufferCapacity, useDirectBuffer, ioThreadTotal);
    }

    public int getSocketSoTimeout() {
        return socketSoTimeout;
    }

    public NioTcpServer setSocketSoTimeout(int socketSoTimeout) {
        this.socketSoTimeout = socketSoTimeout;
        return this;
    }

    public boolean isTcpNoDelay() {
        return tcpNoDelay;
    }

    public NioTcpServer setTcpNoDelay(boolean tcpNoDelay) {
        this.tcpNoDelay = tcpNoDelay;
        return this;
    }

    /**
     * 检测epoll空循环次数, 默认为512
     * */
    public void setSelectorZeroEventCount(int selectorZeroEvent) {
        super.setSelectorZeroEvent(selectorZeroEvent);
    }

    @Override
    public synchronized void bind(InetSocketAddress address) throws IOException {
        if(serverSocketChannel == null) {
            serverSocketChannel = ServerSocketChannel.open();
        }
        serverSocketChannel.bind(address);
    }

    @Override
    public synchronized void start() throws IOException {
        if(serverSocketChannel == null) {
            throw new RuntimeException("请先绑定端口");
        }
        super.start();
        serverSocketChannel.configureBlocking(false);

        ioProcesses = new NioTcpIoProcess[ioThreadTotal];
        for (int i = 0; i < ioThreadTotal; i++) {
            ioProcesses[i] = new NioTcpIoProcess(this);
            ioProcesses[i].start();
        }
        acceptor = new NioTcpAcceptor();
        acceptor.start();
    }


    @Override
    public synchronized void stop()  {

        boolean wasRunning = isRunning;
        if(wasRunning) {
            // 先置为停止, 让 acceptor / io 线程退出循环
            super.stop();
        }

        // 1. 先停止接收新连接
        if(acceptor != null) {
            acceptor.close();
            acceptor = null;
        }

        // 2. 关闭所有 session, 保证 onClose 事件被派发, 释放 body/临时文件等资源
        closeAllSessions();

        // 3. 关闭 io 线程
        if(ioProcesses != null) {
            for (NioTcpIoProcess ioProcess : ioProcesses) {
                if(ioProcess != null) {
                    ioProcess.close();
                }
            }
            ioProcesses = null;
        }

        // 4. 关闭监听端口; 即使只 bind 没有 start 也要释放
        if(serverSocketChannel != null) {
            try {
                serverSocketChannel.close();
            } catch (IOException e) {
                log.debug("关闭serverSocketChannel出错:", e);
            }
            serverSocketChannel = null;
        }

        // 5. 最后关闭事件线程池, 保证前面派发的关闭事件可以执行
        if(wasRunning) {
            shutdownExecutor();
        }
    }



    /***
     * @param keystore 路径
     * @param password 密码
     * @param keyStoreType 私钥类型 JKS 或 PKCS12）, 推荐 PKCS12
     * @param protocol  jdk8(SSL,SSLv2,SSLv3,TLS,TLSv1,TLSv1.1,TLSv1.2) the standard name of the requested protocol.
     *          See the SSLContext section in the <a href=
     * "{@docRoot}/../technotes/guides/security/StandardNames.html#SSLContext">
     *          Java Cryptography Architecture Standard Algorithm Name
     *          Documentation</a>
     *          for information about standard protocol names.
     */
    public void setKeyStoreAndEnableSSL(String keystore, String password, String keyStoreType, String protocol) throws Exception {
        char[] pwdCharArr = password.toCharArray();
        KeyStore ks = KeyStore.getInstance(keyStoreType); // 加载服务端证书密钥库（JKS 或 PKCS12）, 推荐 PKCS12
        try (FileInputStream fis = new FileInputStream(keystore)) {
            ks.load(fis, pwdCharArr);
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(
                KeyManagerFactory.getDefaultAlgorithm()
        );
        kmf.init(ks, pwdCharArr);

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm()
        );
        tmf.init((KeyStore) null);

        sslContext = SSLContext.getInstance(protocol);
        sslContext.init(
                kmf.getKeyManagers(),
                tmf.getTrustManagers(),
                new SecureRandom()
        );

        enableSSL = true;
        throw new RuntimeException("暂时没有实现, 因为目前都是在用nginx代理");
    }

    public boolean isEnableSSL() {
        return enableSSL;
    }

    class NioTcpAcceptor extends Thread {
        Selector selector;

        NioTcpAcceptor() throws IOException {
            selector = Selector.open();
            serverSocketChannel.register(selector, SelectionKey.OP_ACCEPT);
            setName("lotus accept thread");
        }

        public void close() {
            if(selector != null) {
                selector.wakeup();
            }
            try {
                join(10000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if(selector != null) {
                try {
                    selector.close();
                } catch (IOException e) {
                    log.debug("关闭selector出错:", e);
                }
            }
        }

        @Override
        public void run() {
            int ioProcessBound = 0;
            while (isRunning()) {
                try {
                    if(selector.select(selectTimeout) == 0) {
                        Utils.SLEEP(1);
                        continue;
                    }

                    Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                    while(keys.hasNext()) {
                        SelectionKey key = keys.next();
                        keys.remove();
                        if(key.isAcceptable()) {
                            try {
                                SocketChannel client = serverSocketChannel.accept();
                                if(client == null) continue;
                                if(socketSoTimeout > 0) {
                                    client.socket().setSoTimeout(socketSoTimeout);
                                }
                                if(tcpNoDelay) {
                                    client.socket().setTcpNoDelay(true);
                                }
                                //不用设置此值, 看起来操作系统会自动优化
                                //client.socket().setReceiveBufferSize(buff_cache_size);
                                //client.socket().setSendBufferSize(buff_cache_size);

                                try {
                                    if(ioProcessBound >= ioProcesses.length) {
                                        ioProcessBound = 0;
                                    }
                                    ioProcesses[ioProcessBound].putChannel(client, false);
                                    ioProcessBound ++;
                                } catch (Exception e) {
                                    log.debug("处理连接失败:", e);
                                }
                            } catch (Exception e) {
                                log.debug("接收连接失败:", e);
                            }
                        }
                    }

                } catch (IOException e) {
                    log.error("acceptor selector error:", e);
                    continue;
                }
            }
        }
    }

}
