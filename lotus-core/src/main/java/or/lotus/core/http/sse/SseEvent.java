package or.lotus.core.http.sse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个 SSE 事件.
 * <p>
 * 编码后的格式:
 * <pre>
 * id: 1
 * event: message
 * retry: 3000
 * data: line1
 * data: line2
 *
 * </pre>
 */
public final class SseEvent {
    private final String id;
    private final String event;
    private final String data;
    private final Long retry;
    private final String comment;

    private SseEvent(Builder builder) {
        this.id = builder.id;
        this.event = builder.event;
        this.data = builder.data;
        this.retry = builder.retry;
        this.comment = builder.comment;
    }

    public String getId() {
        return id;
    }

    public String getEvent() {
        return event;
    }

    public String getData() {
        return data;
    }

    public Long getRetry() {
        return retry;
    }

    public String getComment() {
        return comment;
    }

    public boolean isComment() {
        return comment != null;
    }

    /** 编码为一个完整 SSE 帧 */
    public byte[] encode() {
        StringBuilder sb = new StringBuilder(64);

        if (comment != null) {
            for (String line : splitLines(comment)) {
                sb.append(": ").append(line).append('\n');
            }
            sb.append('\n');
            return sb.toString().getBytes(StandardCharsets.UTF_8);
        }

        if (id != null) {
            sb.append("id: ").append(sanitize(id)).append('\n');
        }
        if (event != null) {
            sb.append("event: ").append(sanitize(event)).append('\n');
        }
        if (retry != null) {
            sb.append("retry: ").append(retry).append('\n');
        }
        if (data != null) {
            for (String line : splitLines(data)) {
                sb.append("data: ").append(line).append('\n');
            }
        }
        sb.append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String sanitize(String value) {
        if (value.indexOf('\r') == -1 && value.indexOf('\n') == -1) {
            return value;
        }
        return value.replace('\r', ' ').replace('\n', ' ');
    }

    private static List<String> splitLines(String value) {
        List<String> lines = new ArrayList<>(4);
        int start = 0;
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == '\n' || c == '\r') {
                lines.add(value.substring(start, i));
                if (c == '\r' && i + 1 < len && value.charAt(i + 1) == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        lines.add(value.substring(start));
        return lines;
    }

    public static final class Builder {
        private String id;
        private String event;
        private String data;
        private Long retry;
        private String comment;

        public Builder id(String id) {
            this.id = id;
            return this;
        }

        public Builder event(String event) {
            this.event = event;
            return this;
        }

        public Builder data(String data) {
            this.data = data;
            return this;
        }

        public Builder retry(long retry) {
            this.retry = retry;
            return this;
        }

        public Builder comment(String comment) {
            this.comment = comment;
            return this;
        }

        public SseEvent build() {
            return new SseEvent(this);
        }
    }
}
