package androidx.media3.datasource;

import android.os.Build;
import com.coveplayer.client.ConnectionKt;
import com.coveplayer.core.HttpsOrigin;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

// Media3 1.1.1 只在包内开放连接钩子。让 Media3 逐跳处理重定向，
// 在写入认证头之前检查每个目标，避免旧系统自动转发跨域请求。
@SuppressWarnings("deprecation")
public final class SameOriginHttpDataSource extends DefaultHttpDataSource {
    private final HttpsOrigin server;

    private final SSLSocketFactory sockets;

    private final Map<String, String> headers;

    public SameOriginHttpDataSource(HttpsOrigin server, SSLSocketFactory sockets, Map<String, String> headers) {
        super(ConnectionKt.TV_USER_AGENT, DEFAULT_CONNECT_TIMEOUT_MILLIS,
                DEFAULT_READ_TIMEOUT_MILLIS, true, new HttpDataSource.RequestProperties());
        this.server = server;
        this.sockets = sockets;
        this.headers = headers;
    }

    @Override
    HttpURLConnection openConnection(URL url) throws IOException {
        if (!server.allowsResource(url.toString())) {
            throw new IOException("媒体地址超出允许的连接范围");
        }
        HttpURLConnection connection = super.openConnection(url);
        if (server.sameServer(url.toString())) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                connection.setRequestProperty(header.getKey(), header.getValue());
            }
        }
        if (Build.VERSION.SDK_INT < 21 && connection instanceof HttpsURLConnection) {
            // Android 4.x 的系统连接默认协议可能与登录不同，沿用 OkHttp 选择的 TLS 上下文。
            ((HttpsURLConnection) connection).setSSLSocketFactory(sockets);
        }
        return connection;
    }
}
