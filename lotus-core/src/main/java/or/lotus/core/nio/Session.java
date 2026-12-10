package or.lotus.core.nio;

import or.lotus.core.common.DateUtils;
import or.lotus.core.common.Utils;

import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public abstract class Session {
    protected ConcurrentHashMap<Object, Object> attrs = null;
    protected NioContext context = null;
    protected long lastActive = 0l;
    protected long createTime = 0l;
    protected volatile boolean closed = false;
    protected volatile boolean isRunningEvent = false;
    protected ProtocolCodec codec = null;
    protected IoHandler handler = null;
    protected LinkedBlockingQueue<Runnable> eventList = null;
    protected LinkedBlockingQueue<Object> waitSendMessageList = null;
    protected int id;
    protected LotusByteBuffer readCache = null;

    protected IoProcess ioProcess = null;
    protected ReadWriteLock codecRwLock = new ReentrantReadWriteLock();
    protected volatile HashedWheelTimer.HashedWheelTimeout wheelTimeout = null;
    /** 当前 session 的空闲时间覆盖值, <=0 表示使用 context 的默认值 */
    protected volatile int idleTime = 0;

    public Session(NioContext context, IoProcess ioProcess) {
        this.context = context;
        this.ioProcess = ioProcess;
        synchronized (context.sessions) {
            do {
                id = context.nextSessionId();
            } while(context.sessions.get(id) != null);

            context.sessions.put(id, this);
        }

        createTime = System.currentTimeMillis();
        attrs = new ConcurrentHashMap<Object, Object>();
        codec = context.getProtocolCodec();
        handler = context.getHandler();
        eventList = new LinkedBlockingQueue<Runnable>();
        waitSendMessageList = new LinkedBlockingQueue<>(context.maxMessageSendListCapacity);
        lastActive = System.currentTimeMillis();

        // 将session加入哈希时间轮进行空闲检测
        if(context.getWheelTimer() != null) {
            context.getWheelTimer().addTimeout(this, getEffectiveIdleTime());
        }
    }

    /** 如果消息有需要释放的资源, 请实现 AutoCloseable 接口, 当消息编码完成并写出到socket后会调用 AutoCloseable.close() */
    public boolean write(Object data) {
        // 与 closeNow 的清理使用同一把锁, 避免消息在关闭清理之后入队导致永远不会被发送/释放
        synchronized (waitSendMessageList) {
            if(closed) {
                closeMessage(data);
                return false;
            }
            return waitSendMessageList.offer(data);
        }
    }

    /** 关闭消息持有的资源 */
    public static void closeMessage(Object data) {
        if(data instanceof AutoCloseable) {
            Utils.closeable((AutoCloseable) data);
        }
    }

    public int getWaitSendMessageCount() {
        return waitSendMessageList.size();
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * 立即关闭该链接
     */
    public void closeNow() {
        synchronized (this) {
            if(closed) return ;
            closed = true;
        }
        // 从时间轮中移除空闲检测
        if(context.getWheelTimer() != null) {
            context.getWheelTimer().removeTimeout(this);
        }
        synchronized (context.sessions) {
            context.sessions.remove(id);
        }
        ioProcess.addPendingTask(() -> {
            if(readCache != null) {
                while(readCache.release() == false);
            }
        });
        // 无论服务是否已经停止都派发关闭事件, 否则停机时 handler.onClose 不会执行, 资源(临时文件/channel等)无法释放
        pushEventRunnable(new IoEventRunnable(null, IoEventRunnable.IoEventType.SESSION_CLOSE, this, context));

        synchronized (waitSendMessageList) {
            for (Object obj : waitSendMessageList) {
                closeMessage(obj);
            }
            waitSendMessageList.clear();
        }
    }

    public void pushEventRunnable(Runnable run) {
        //保证事件并发时的顺序, 用同一个线程执行
        synchronized (eventList) {
            if(!isRunningEvent) {
                isRunningEvent = true;
                context.executeEvent(run);
            }else{
                eventList.add(run);
            }
        }
    }

    protected Runnable pullEventRunnable() {
        Runnable run = eventList.poll();
        if(run == null) {
            synchronized (eventList) {
                run = eventList.poll();
                if(run == null) {
                    isRunningEvent = false;
                }
            }
        }
        return run;
    }

    public void setReadCache(LotusByteBuffer readCache) {
        this.readCache = readCache;
    }

    public synchronized LotusByteBuffer getReadCache() {
        if(readCache == null) {
            readCache = (LotusByteBuffer) context.pulledByteBuffer();
        }
        return readCache;
    }

    public void setLastActive(long timeMillis) {
        lastActive = timeMillis;
        // 每次活跃时重置时间轮中的超时
        if(context.getWheelTimer() != null) {
            context.getWheelTimer().resetTimeout(this, getEffectiveIdleTime());
        }
    }

    /** 当前 session 实际使用的空闲时间(毫秒) */
    public int getEffectiveIdleTime() {
        return idleTime > 0 ? idleTime : context.getSessionIdleTime();
    }

    /** 设置当前 session 独立的空闲时间(毫秒), <=0 表示使用 context 默认值 */
    public void setIdleTime(int idleTime) {
        this.idleTime = idleTime;
        if(context.getWheelTimer() != null) {
            context.getWheelTimer().resetTimeout(this, getEffectiveIdleTime());
        }
    }

    public int getIdleTime() {
        return idleTime;
    }

    public long getLastActive() {
        return lastActive;
    }

    public long getCreateTime() {
        return createTime;
    }

    public Object getAttr(Object key, Object defVal) {
        Object val = attrs.get(key);
        if(val == null) return defVal;
        return val;
    }

    public Object getAttr(Object key) {
        return getAttr(key, null);
    }

    public void setAttr(Object key, Object val) {
        attrs.put(key, val);
    }

    public Object removeAttr(Object key) {
        return attrs.remove(key);
    }

    public int getId() {
        return id;
    }

    public  ProtocolCodec getCodec() {
        try {
            codecRwLock.readLock().lock();
            return codec;
        } finally {
            codecRwLock.readLock().unlock();
        }
    }

    public void setCodec(ProtocolCodec codec) {
        try {
            codecRwLock.writeLock().lock();
            this.codec = codec;
        } finally {
            codecRwLock.writeLock().unlock();
        }
    }

    public IoHandler getHandler() {
        return handler;
    }

    public void setHandler(IoHandler handler) {
        this.handler = handler;
    }

    public abstract InetSocketAddress getRemoteAddress();

    public abstract InetSocketAddress  getLocalAddress();


    @Override
    public String toString() {
        final StringBuffer sb = new StringBuffer("Session{");
        sb.append("lastActive=").append(DateUtils.format(lastActive));
        sb.append(", closed=").append(closed);
        sb.append(", waitSendMessageList=").append(waitSendMessageList.size());
        sb.append(", id=").append(id);
        sb.append('}');
        return sb.toString();
    }
}
