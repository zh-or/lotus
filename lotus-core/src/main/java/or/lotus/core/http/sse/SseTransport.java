package or.lotus.core.http.sse;

/**
 * SSE 传输层适配接口, 由具体的 http 容器实现.
 */
public interface SseTransport {

    /**
     * 发送一个完整的 SSE 帧(已经编码为 UTF-8 字节).
     *
     * @return 是否成功入队
     */
    boolean write(byte[] frame);

    /** 正常结束: 发送结束块并关闭连接 */
    void complete();

    /** 异常结束: 直接中断连接 */
    void abort(Throwable cause);
}
