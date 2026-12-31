package com.example.website.module.music.application;

import com.example.website.module.music.api.dto.MusicSource;
import com.example.website.module.music.api.dto.PlayInfo;
import okhttp3.HttpUrl;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Component
public class PlayUrlRouter {
    private final LxStreamTicket lxStreamTicket;

    // Required at startup so LX proxy URLs cannot silently bypass ticket routing.
    public PlayUrlRouter(LxStreamTicket lxStreamTicket) {
        this.lxStreamTicket = lxStreamTicket;
    }

    /** Probe eligibility is narrower than the media proxy allowlist. Playback does not run a probe. */
    boolean shouldVerifyRemotePlayUrl(PlayInfo info) {
        String host = remoteHost(info);
        return host != null && isKnownCdnHost(host);
    }

    /** Only remote plaintext catalogs are eligible for probing or server-side relay. */
    private static String remoteHost(PlayInfo info) {
        if (info == null) return null;
        MusicSource effective = info.getActualSource() != null ? info.getActualSource() : info.getSource();
        if (effective != MusicSource.QQ && effective != MusicSource.NETEASE && effective != MusicSource.KUWO) {
            return null;
        }
        String url = info.getPlayUrl();
        if (url == null || url.isEmpty()) return null;
        HttpUrl parsed = HttpUrl.parse(url);
        if (parsed == null) return null; // Includes same-origin stream paths.
        String scheme = parsed.scheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        String host = parsed.host().toLowerCase(Locale.ROOT);
        return host.isEmpty() || isPrivateOrLocalHost(host) ? null : host;
    }

    /** Hosts we know serve the plaintext catalogs. Whitelisting keeps the probe bounded. */
    private static boolean isKnownCdnHost(String host) {
        return host.equals("wx.music.tc.qq.com")
                || host.endsWith(".tc.qq.com")
                || host.endsWith(".qqmusic.qq.com")
                || host.endsWith(".music.126.net")
                || host.equals("music.126.net")
                || host.endsWith(".kuwo.cn")
                || host.equals("kuwo.cn");
    }

    /**
     * Mirror of DEFAULT_MEDIA_PROXY_ALLOWED_HOSTS in server/ecs-server.mjs:
     * hosts the /_media proxy will relay. Anything else (bare IPs, unknown
     * decrypt proxies from LX scripts) must go through the ticket stream,
     * because the proxy would 403 it. Keep the two lists in sync.
     */
    private static boolean isMediaProxyAllowedHost(String host) {
        String[] allowed = {
                "kuwo.cn", "tunefree.sayqz.com", "wx.music.tc.qq.com",
                "music.126.net", "74520.xyz", "gtimg.cn", "qq.com",
                "126.net", "163.com", "douyinpic.com", "byteimg.com",
                "pstatp.com",
        };
        for (String suffix : allowed) {
            if (host.equals(suffix) || host.endsWith("." + suffix)) return true;
        }
        return false;
    }

    /** Reject loopback, private, link-local and metadata hosts to prevent SSRF. */
    private static boolean isPrivateOrLocalHost(String host) {
        if (host.equals("localhost") || host.endsWith(".localhost")
                || host.equals("::1") || host.endsWith(".local") || host.endsWith(".internal")) {
            return true;
        }
        // IPv4 literal (OkHttp normalises IPv6 literals to bracketed form, handled above).
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            try {
                int a = Integer.parseInt(parts[0]);
                int b = Integer.parseInt(parts[1]);
                if (a == 10 || a == 127 || a == 0 || a >= 224) return true;       // private/loopback/reserved/multicast
                if (a == 169 && b == 254) return true;                             // link-local / cloud metadata
                if (a == 172 && b >= 16 && b <= 31) return true;                   // private
                if (a == 192 && b == 168) return true;                             // private
                if (a == 100 && b >= 64 && b <= 127) return true;                  // CGNAT
            } catch (NumberFormatException ignored) {
                // Not a dotted IPv4 literal; continue with hostname checks.
            }
        }
        return false;
    }

    /**
     * Audio goes direct from the upstream CDN to the browser by default: relaying every
     * byte through this ECS (3 Mbps uplink) made playback stutter as soon as more than
     * one listener streamed FLAC. Corporate/restricted networks may still block the
     * third-party CDNs, so we also hand the client a same-origin media-proxy URL
     * (/_media?url=..., served by the ECS Node server, which follows redirects and
     * relays Range requests) in {@code proxyPlayUrl}; the client switches to it only
     * when direct playback errors or stalls. Applied only to the response handed to
     * the client — the cache keeps the original absolute URL so probes/TTL stay correct.
     */
    PlayInfo attachProxyPlayUrl(PlayInfo info) {
        String host = remoteHost(info);
        if (host == null) return info;
        String url = info.getPlayUrl();
        if (isMediaProxyAllowedHost(host)) {
            info.setProxyPlayUrl("/_media?url=" + URLEncoder.encode(url, StandardCharsets.UTF_8));
            return info;
        }
        // LX script resolvers return decrypt-proxy URLs on bare IP / unknown
        // hosts: browsers reject them (cert mismatch) and the /_media proxy
        // whitelist 403s them, so playback died despite successful resolution.
        // Hand out a same-origin signed ticket stream instead and keep the
        // upstream URL server-side. Only these URLs relay through our egress;
        // known CDNs above stay direct.
        if (lxStreamTicket != null) {
            info.setPlayUrl("/api/public/music/lx/stream?ticket=" + lxStreamTicket.issue(url));
            info.setProxyPlayUrl(null);
        }
        return info;
    }
}
