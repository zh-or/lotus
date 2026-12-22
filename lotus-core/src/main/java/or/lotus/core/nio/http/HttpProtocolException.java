package or.lotus.core.nio.http;

/**
 * HTTP 协议层错误(如请求解析失败、请求头/请求体过大、范围不满足等)。
 * 服务端只返回最小错误响应(无 body)并关闭连接。
 */
public class HttpProtocolException extends RuntimeException {
    private final int httpCode;
    private final HttpRequest request;

    public HttpProtocolException(int httpCode, HttpRequest request, String message) {
        super(message);
        this.httpCode = httpCode;
        this.request = request;
    }

    public int getHttpCode() {
        return httpCode;
    }

    public HttpRequest getRequest() {
        return request;
    }
}
