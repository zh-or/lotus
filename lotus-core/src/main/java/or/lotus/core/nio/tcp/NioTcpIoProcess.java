package or.lotus.core.nio.tcp;

import or.lotus.core.common.Utils;
import or.lotus.core.nio.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.util.Iterator;
import java.util.concurrent.LinkedBlockingQueue;

public class NioTcpIoProcess extends IoProcess {

    protected LinkedBlockingQueue<NioTcpSession> connectedSession = null;
    protected Selector selector = null;

    public NioTcpIoProcess(NioContext context) throws IOException {
        super(context);
        connectedSession = new LinkedBlockingQueue<NioTcpSession>();
        selector = Selector.open();
    }

    public NioTcpSession putChannel(SocketChannel client, boolean isClient) throws IOException {

        NioTcpSession session = new NioTcpSession(context, client, this);
        if(isClient) {
            addPendingTask(() -> {
                try {
                    session.key = session.channel.register(selector, SelectionKey.OP_CONNECT, /*atth*/session);
                } catch (ClosedChannelException e) {
                    throw new RuntimeException(e);
                }
            });
        } else {
            if(!connectedSession.add(session)) {
                throw new RuntimeException("待处理连接队列已满:" + connectedSession.size());
            }
        }
        selector.wakeup();
        return session;
    }

    @Override
    public void wakeup() {
        if(selector != null) {
            selector.wakeup();
        }
    }

    int selectorZeroEvent = 0;
    long selectorZeroEventBeginDate = 0;

    @Override
    public void process() {
        //1. 处理连接的session
        handleConnected();
        //selector.wakeup();

        //2. 处理事件
        try {
            if(selector.select(context.getSelectTimeout()) == 0) {
                // selector 没有任何注册的 key 时会立即返回 0, 这属于正常情况, 不是 epoll 空轮询
                if(selector.keys().isEmpty()) {
                    selectorZeroEvent = 0;
                    selectorZeroEventBeginDate = 0;
                } else {
                    selectorZeroEvent ++;
                    if(selectorZeroEventBeginDate == 0) {
                        selectorZeroEventBeginDate = System.currentTimeMillis();
                    }

                    if(selectorZeroEvent > context.getSelectorZeroEvent()) {
                        if((System.currentTimeMillis() - selectorZeroEventBeginDate) < context.getSelectTimeout()) {
                            //epoll bug
                            try {
                                Selector newSelector = Selector.open();
                                Iterator<SelectionKey> keys = selector.keys().iterator();
                                while(keys.hasNext()) {
                                    if (!context.isRunning()) {
                                        //已经停止了
                                        return;
                                    }
                                    SelectionKey key = keys.next();
                                    if(!key.isValid()) {
                                        continue;
                                    }
                                    Object attachment = key.attachment();
                                    int interestOps = key.interestOps();
                                    key.cancel();
                                    try {
                                        SelectionKey newKey = key.channel().register(newSelector, interestOps, attachment);
                                        if(attachment instanceof NioTcpSession) {
                                            //同步 session 中的 key, 否则写事件会一直操作已经取消的旧 key
                                            ((NioTcpSession) attachment).key = newKey;
                                        }
                                    } catch (ClosedChannelException e) {
                                        //log.trace("key 已经关闭:", e);
                                    }
                                }
                                try {
                                    selector.close();
                                } catch (Throwable e) {
                                    log.error("epoll bug 关闭旧selector出错:", e);
                                }

                                selector = newSelector;
                            } catch (Exception e) {
                                log.error("触发了epoll bug, 重开Selector出错:", e);
                                return;
                            }
                        }
                        //reset
                        selectorZeroEvent = 0;
                        selectorZeroEventBeginDate = 0;
                    }
                }

                //空闲的时候处理? 先这样
                if(context.getSessionIdleTime() != 0) {
                    handleIdle();
                }
                Utils.SLEEP(1);
                return;
            }
        } catch (IOException e) {
            log.error("轮训事件出错:", e);
        }
        selectorZeroEvent = 0;
        selectorZeroEventBeginDate = 0;


        NioTcpSession session;
        Iterator<SelectionKey> keys = selector.selectedKeys().iterator();

        while(keys.hasNext()) {
            if (!context.isRunning()) {
                //已经停止了
                return;
            }

            SelectionKey key = keys.next();
            keys.remove();
            session = (NioTcpSession) key.attachment();
            if(session == null) {
                try {
                    key.channel().close();
                    continue;
                } catch (IOException e) {
                    log.debug("无session的连接?", e);
                }
            }
            if(session.isClosed()) {
                continue;
            }
            if(!key.isValid()) {
                //key已经被关闭
                session.closeNow();
                continue;
            }
            try {
                if(key.isConnectable()) {
                    if(session.channel.finishConnect()) {
                        session.key = session.channel.register(selector, SelectionKey.OP_READ, /*atth*/session);
                        synchronized (session) {
                            session.notifyAll();
                        }
                        session.pushEventRunnable(new IoEventRunnable(null, IoEventRunnable.IoEventType.SESSION_CONNECTION, session, context));
                    } else {
                        session.closeNow();
                        continue;
                    }
                }
            } catch (IOException e) {
                session.closeNow();
                continue;
            }

            try {
                if(key.isReadable() && !session.isClosed()) {/*call decode */
                    handleReadData(key, session);
                }
                /*这里判断 key.isValid() 是因为在上面读的时候可能出现连接断开了*/
                if(key.isValid() && key.isWritable() && !session.isClosed()) {
                    handleWriteData(key, session);
                }
            } catch (IOException e) {
                log.debug("读写取数据出错:" + session.getId(), e);
                session.closeNow();
            } catch (Exception e) {
                session.pushEventRunnable(new IoEventRunnable(e, IoEventRunnable.IoEventType.SESSION_EXCEPTION, session, context));
            }
        }
    }

    protected void handleConnected() {
        NioTcpSession session;
        while((session = connectedSession.poll()) != null) {
            try {

                IoHandler handler = session.getHandler();
                try {
                    handler.onBeforeConnection(session);
                } catch (Exception e) {
                    log.debug("连接前处理出错:", e);
                    session.closeNow();
                    session = null;
                    continue;
                }
                session.channel.configureBlocking(false);
            } catch (IOException e) {
                log.debug("连接 配置异步/关闭 出错:", e);
            }

            try {
                session.key = session.channel.register(selector, SelectionKey.OP_READ, /*atth*/session);
            } catch (ClosedChannelException e) {
                log.debug("链接在连接成功之前关闭:", e);
                continue;
            }
            session.pushEventRunnable(new IoEventRunnable(null, IoEventRunnable.IoEventType.SESSION_CONNECTION, session, context));
        }
    }

    protected void handleIdle() {
        // 空闲检测已由 HashedWheelTimer 接管, 此方法保留用于兼容
    }

    protected ByteBuffer ioProcessByteBuffer = null;

    protected void handleReadData(SelectionKey key, NioTcpSession session) throws Exception {
        int readLen;
        boolean hasPack = false;

        do {
            //使用一个缓存在IoProcess的ByteBuffer, 避免缓存在session内 高并发时占用过多内存
            //这里最多缓存当前开启的IoProcess线程相同数量的ByteBuffer
            //当读取到数据后会则会把这个缓存对象给session, 自己再重新获取一个ByteBuffer
            if(ioProcessByteBuffer == null) {
                ioProcessByteBuffer = context.getByteBufferFormCache();
            }

            readLen = session.channel.read(ioProcessByteBuffer);

            if(readLen < 0) {/*EOF*/
                session.closeNow();
                return;
            }
            if(readLen > 0) {
                LotusByteBuffer sessionReadCache = session.getReadCache();
                sessionReadCache.append(ioProcessByteBuffer);
                ioProcessByteBuffer = null;
                session.setLastActive(System.currentTimeMillis());
                ProtocolDecoderOutput out = new ProtocolDecoderOutput();
                sessionReadCache.flip();
                try {
                    hasPack = session.getCodec().decode(session, sessionReadCache, out);
                    if(session.isClosed()) {
                        return;
                    }
                } catch (Throwable e) {
                    context.executeEvent(new IoEventRunnable(e, IoEventRunnable.IoEventType.SESSION_EXCEPTION, session, context));
                    return;
                } finally {
                    sessionReadCache.compact();
                }
                if(hasPack) {
                    session.pushEventRunnable(new IoEventRunnable(out.read(), IoEventRunnable.IoEventType.SESSION_RECEIVE_DATA, session, context));
                }
            }
        } while(readLen > 0 && hasPack/*没有收到正确的包则不一直接收, 以免恶意数据导致一直申请内存导致爆炸*/);
    }

    protected void handleWriteData(SelectionKey key, NioTcpSession session) throws Exception {
        // 1. 继续写上次没有写完的数据, 写不动时注册 OP_WRITE 后返回, 不再阻塞 IO 线程
        if(!flushPendingWrites(session)) {
            setWriteInterest(key);
            return;
        }

        // 2. 编码并发送队列中的新消息
        Object msg;
        while((msg = session.pollMessage()) != null) {
            if(session.isClosed() || session.isWriteClosed()) {
                Session.closeMessage(msg);
                session.releasePendingWrites();
                clearWriteInterest(key);
                return;
            }

            NioTcpSession.PendingWrite task = new NioTcpSession.PendingWrite(msg);
            try {
                encodeMessage(session, task);
            } catch (Exception e) {
                task.release();
                session.clearPendingWrites();
                context.executeEvent(new IoEventRunnable(e, IoEventRunnable.IoEventType.SESSION_EXCEPTION, session, context));
                clearWriteInterest(key);
                return;
            }

            synchronized (session.writeLock) {
                if(session.isClosed() || session.isWriteClosed()) {
                    task.release();
                    clearWriteInterest(key);
                    return;
                }
                session.pendingWrites.addLast(task);
            }

            if(!flushPendingWrites(session)) {
                setWriteInterest(key);
                return;
            }
        }

        if(!session.isClosed() && session.isCloseOnFlush) {
            session.channel.shutdownInput();
            session.channel.shutdownOutput();
            addPendingTask(session::closeNow);
            return;
        }

        clearWriteInterest(key);
    }

    /**
     * 调用编码器编码一条消息(或同一条消息的下一段数据)
     * @return 编码器返回的值
     */
    protected boolean encodeMessage(NioTcpSession session, NioTcpSession.PendingWrite task) throws Exception {
        EncodeOutByteBuffer out = new EncodeOutByteBuffer(context, true);
        boolean encodeDone;
        try {
            encodeDone = session.getCodec().encode(session, task.msg, out);
        } catch (Exception e) {
            out.release();
            throw e;
        }
        task.setOut(out, encodeDone);
        return encodeDone;
    }

    /** 单次写事件最多写出的字节数, 防止大响应/大文件长时间占用 IO 线程 */
    protected static final int WRITE_BATCH_SIZE = 256 * 1024;

    /**
     * 把 session 中待写出的数据尽量写入 channel
     * @return true 表示数据已经写完, false 表示 channel 暂时不可写或已达到单次写入上限, 需要 OP_WRITE
     */
    protected boolean flushPendingWrites(NioTcpSession session) throws Exception {
        synchronized (session.writeLock) {
            if(session.writeClosed) {
                return true;
            }
            int written = 0;
            NioTcpSession.PendingWrite task;
            while((task = session.pendingWrites.peekFirst()) != null) {
                while(task.index < task.buffers.length) {
                    EncodeOutByteBuffer.OutWrapper buff = task.buffers[task.index];
                    if(buff.isBuffer) {
                        ByteBuffer buffer = buff.buffer;
                        while(buffer.hasRemaining()) {
                            int send = session.channel.write(buffer);
                            if(send <= 0) {
                                return false;
                            }
                            written += send;
                            if(written >= WRITE_BATCH_SIZE) {
                                return false;
                            }
                        }
                    } else {
                        while(buff.size > 0) {
                            long step = Math.min(Integer.MAX_VALUE, buff.size);
                            long send = buff.fileChannel.transferTo(buff.pos, step, session.channel);
                            if(send <= 0) {
                                // 等待 socket 可写, 不能自旋
                                return false;
                            }
                            buff.pos += send;
                            buff.size -= send;
                            written += send;
                            if(written >= WRITE_BATCH_SIZE) {
                                return false;
                            }
                        }
                    }
                    task.index++;
                }

                task.releaseOut();
                if(!task.encodeDone) {
                    // 编码器表示数据还没发完, 继续编码下一段
                    boolean encodeDone;
                    try {
                        encodeDone = encodeMessage(session, task);
                    } catch (Exception e) {
                        session.pendingWrites.pollFirst();
                        task.release();
                        session.clearPendingWrites();
                        context.executeEvent(new IoEventRunnable(e, IoEventRunnable.IoEventType.SESSION_EXCEPTION, session, context));
                        return true;
                    }
                    if(task.hasBuffers()) {
                        continue;
                    }
                    if(!encodeDone) {
                        log.warn("编码器没有产出任何数据但返回 false, 丢弃该消息, session: {}", session.getId());
                    }
                }

                // 当前消息已全部写出
                session.pendingWrites.pollFirst();
                session.setLastActive(System.currentTimeMillis());
                context.executeEvent(new IoEventRunnable(task.msg, IoEventRunnable.IoEventType.SESSION_SENT, session, context));
                task.closeMsg();
            }
            return true;
        }
    }

    protected void setWriteInterest(SelectionKey key) {
        if(key != null && key.isValid()) {
            try {
                key.interestOps(key.interestOps() | SelectionKey.OP_WRITE);
            } catch (CancelledKeyException ignore) {}
        }
    }

    protected void clearWriteInterest(SelectionKey key) {
        if(key != null && key.isValid()) {
            try {
                key.interestOps(key.interestOps() & (~SelectionKey.OP_WRITE));
            } catch (CancelledKeyException ignore) {}
        }
    }


    @Override
    public void close() {
        if(selector != null) {
            selector.wakeup();
        }
        //等待 process 方法结束
        super.close();

        try {
            if(selector != null) {
                selector.close();
            }
        } catch (Exception e) {
            log.debug("关闭NioTcpIoProcess->selector出错:", e);
        }
    }
}
