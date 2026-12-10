package or.lotus.core.nio.tcp;


import or.lotus.core.nio.EncodeOutByteBuffer;
import or.lotus.core.nio.IoProcess;
import or.lotus.core.nio.NioContext;
import or.lotus.core.nio.Session;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;

public class NioTcpSession  extends Session {
	protected SocketChannel channel;
	protected SelectionKey key;
	protected boolean isCloseOnFlush = false;

	/** 已编码但还未完全写入 channel 的数据, 由 writeLock 保护(IO线程与 closeNow 竞争) */
	protected final ArrayDeque<PendingWrite> pendingWrites = new ArrayDeque<>();
	protected final Object writeLock = new Object();
	/** closeNow 之后不再接收新的待写数据 */
	protected boolean writeClosed = false;

	public NioTcpSession(NioContext context, SocketChannel channel, IoProcess ioProcess) {
		super(context, ioProcess);
		this.channel = channel;
	}

	@Override
	public boolean write(Object data) {
		if(closed) {
			closeMessage(data);
			return false;
		}
		synchronized (waitSendMessageList) {
			if(closed) {
				closeMessage(data);
				return false;
			}
			if(!waitSendMessageList.offer(data)) {
				return false;
			}
		}
		ioProcess.addPendingTask(() -> {
			SelectionKey k = key;
			if(k != null && k.isValid()) {
				try {
					k.interestOps(k.interestOps() | SelectionKey.OP_WRITE);
				} catch (CancelledKeyException ignore) {
				}
			}
		});
		SelectionKey k = key;
		if(k != null) {
			try {
				k.selector().wakeup();
			} catch (Exception ignore) {}
		}
		return true;
	}

	protected Object pollMessage() {
		Object msg = waitSendMessageList.poll();

		return msg;
	}

	protected boolean isWriteClosed() {
		return writeClosed;
	}

	/** 释放所有待写数据, 不关闭写通道 */
	protected void clearPendingWrites() {
		synchronized (writeLock) {
			for (PendingWrite task : pendingWrites) {
				task.release();
			}
			pendingWrites.clear();
		}
	}

	/** closeNow 时调用: 释放待写数据并禁止再接收入队 */
	protected void releasePendingWrites() {
		synchronized (writeLock) {
			writeClosed = true;
			for (PendingWrite task : pendingWrites) {
				task.release();
			}
			pendingWrites.clear();
		}
	}

	/** 会触发关闭事件 */
	@Override
	public void closeNow() {
		releasePendingWrites();
		super.closeNow();
		SelectionKey k = key;
		if(k != null) {
			try {
				k.channel().close();
			} catch (IOException e) {}
			k.cancel();
			try {
				k.selector().wakeup();//清理关闭的 key
			} catch (Exception ignore) {}
		} else if(channel != null) {
			// 还未注册到 selector (key 为空) 时也要关闭 channel, 否则会泄漏文件描述符
			try {
				channel.close();
			} catch (IOException ignore) {}
		}
	}

	/** 将在最后一条消息发送后执行 closeNow */
	public void closeOnFlush() {
		isCloseOnFlush = true;
		// 异步写模式下数据可能已经写完, 这里主动触发一次写事件检查, 避免关闭标记设置后没有后续事件
		ioProcess.addPendingTask(() -> {
			SelectionKey k = key;
			if(k != null && k.isValid()) {
				try {
					k.interestOps(k.interestOps() | SelectionKey.OP_WRITE);
				} catch (CancelledKeyException ignore) {}
				try {
					k.selector().wakeup();
				} catch (Exception ignore) {}
			} else if(!closed) {
				closeNow();
			}
		});
	}

	@Override
	public InetSocketAddress getRemoteAddress() {
		try {
            return (InetSocketAddress) channel.getRemoteAddress();
        } catch (IOException e) {
        }
		return null;
	}

	@Override
	public InetSocketAddress getLocalAddress() {
	    try {
            return (InetSocketAddress) channel.getLocalAddress();
        } catch (IOException e) {}
	    return null;
	}

	/** 已编码但还未完全写入 channel 的消息 */
	protected static final class PendingWrite {
		private static final EncodeOutByteBuffer.OutWrapper[] EMPTY = new EncodeOutByteBuffer.OutWrapper[0];

		final Object msg;
		EncodeOutByteBuffer out;
		EncodeOutByteBuffer.OutWrapper[] buffers = EMPTY;
		int index;
		boolean encodeDone;

		PendingWrite(Object msg) {
			this.msg = msg;
		}

		void setOut(EncodeOutByteBuffer out, boolean encodeDone) {
			this.out = out;
			this.buffers = out.getAllDataBuffer();
			// 编码后的 buffer 处于写模式, 这里统一切换为读模式, 后续继续写时不会重复 flip
			for(EncodeOutByteBuffer.OutWrapper buff : buffers) {
				if(buff.isBuffer) {
					buff.buffer.flip();
				}
			}
			this.index = 0;
			this.encodeDone = encodeDone;
		}

		boolean hasBuffers() {
			return buffers.length > 0;
		}

		void releaseOut() {
			if(out != null) {
				out.release();
				out = null;
			}
			buffers = EMPTY;
			index = 0;
		}

		void closeMsg() {
			Session.closeMessage(msg);
		}

		void release() {
			releaseOut();
			closeMsg();
		}
	}

}
