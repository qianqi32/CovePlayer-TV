package androidx.media3.datasource;

import com.coveplayer.client.HttpRangeSource;
import okhttp3.Call;

// Lite 与现代版共用逐跳鉴权、证书校验和直链缓存，避免系统连接自动转发凭据。
public final class SameOriginHttpDataSource extends HttpRangeSource {
    public SameOriginHttpDataSource(Call.Factory client) {
        super(client, true);
    }
}
