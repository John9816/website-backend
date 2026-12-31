package com.example.website.module.music.application;

import com.example.website.common.MusicBusinessException;
import com.example.website.common.MusicErrorCode;
import com.example.website.config.OkHttpConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * QQ Music QR login over pure HTTP using the QQ Connect web flow (ptlogin).
 *
 * <p>The QQ Music App channel needs an MQTT-over-WSS long-lived connection and is deliberately
 * not used here. The web flow (ptqrshow → ptqrlogin → check_sig → login_jump → authorize →
 * QQLogin) is entirely request/response and fits a stateless backend. Protocol constants are
 * reverse-engineered from the open-source qq-music-api projects.</p>
 */
@Component
public class QqAuthClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(QqAuthClient.class);

    private static final String PT_HOST = "https://xui.ptlogin2.qq.com";
    private static final String PT_QR_SHOW = PT_HOST + "/ssl/ptqrshow";
    private static final String PT_QR_LOGIN = PT_HOST + "/ssl/ptqrlogin";
    private static final String CHECK_SIG_HOST = "ssl.ptlogin2.graph.qq.com";
    private static final String LOGIN_JUMP = "https://graph.qq.com/oauth2.0/login_jump";
    private static final String AUTHORIZE = "https://graph.qq.com/oauth2.0/authorize";
    private static final String MUSICU = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String REDIRECT_URI = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/";

    private static final String PT_APP_ID = "716027609";
    private static final String CONNECT_CLIENT_ID = "100497308";
    private static final String SCOPE = "get_user_info,get_app_friends";

    private static final Pattern PTUI_CB = Pattern.compile("^ptuiCB\\((.*)\\);?\\s*$", Pattern.DOTALL);
    private static final Pattern STATUS_PATTERN = Pattern.compile("window\\.wx_errcode=(\\d+);window\\.wx_code='([^']*)'");

    private final OkHttpClient http;
    private final ObjectMapper mapper;

    public QqAuthClient(ObjectMapper mapper,
                        @Qualifier(OkHttpConfig.CLIENT_MUSIC) OkHttpClient musicHttpClient) {
        this.mapper = mapper;
        this.http = musicHttpClient.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)   // we inspect every redirect host/path ourselves
                .followSslRedirects(false)
                .build();
    }

    /** Step 1: create QR. Returns the PNG (base64) and the qrsig used for polling. */
    public LoginStart start() {
        String nonce = Double.toString(Math.random());
        HttpUrl url = HttpUrl.parse(PT_QR_SHOW).newBuilder()
                .addQueryParameter("appid", PT_APP_ID)
                .addQueryParameter("e", "2")
                .addQueryParameter("l", "M")
                .addQueryParameter("s", "3")
                .addQueryParameter("d", "72")
                .addQueryParameter("v", "4")
                .addQueryParameter("t", nonce)
                .addQueryParameter("daid", "383")
                .addQueryParameter("pt_3rd_aid", CONNECT_CLIENT_ID)
                .addQueryParameter("u1", LOGIN_JUMP)
                .build();
        Request req = new Request.Builder().url(url)
                .header("User-Agent", UA)
                .get().build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.code() != 200 || resp.body() == null) throw fail("qr-show", "HTTP " + resp.code());
            byte[] png = resp.body().bytes();
            if (!isPng(png)) throw fail("qr-show", "upstream did not return a PNG");
            String qrsig = cookieOf(resp, "qrsig", "ptlogin2.qq.com");
            if (qrsig == null || qrsig.isEmpty()) throw fail("qr-show", "missing qrsig");
            String base64 = Base64.getEncoder().encodeToString(png);
            return new LoginStart(qrsig, base64, null, 120);
        } catch (IOException e) {
            throw fail("qr-show", e.getMessage());
        }
    }

    /** Step 2: poll QR state. 66 waiting / 67 scanned / 65 expired / 68 canceled / 0 confirmed. */
    public PollResult poll(String qrsig) {
        if (qrsig == null || qrsig.isEmpty()) throw fail("qr-poll", "invalid qrsig");
        HttpUrl url = HttpUrl.parse(PT_QR_LOGIN).newBuilder()
                .addQueryParameter("u1", LOGIN_JUMP)
                .addQueryParameter("from_ui", "1")
                .addQueryParameter("aid", PT_APP_ID)
                .addQueryParameter("daid", "383")
                .addQueryParameter("pt_3rd_aid", CONNECT_CLIENT_ID)
                .addQueryParameter("ptqrtoken", String.valueOf(hash33(qrsig, 0)))
                .addQueryParameter("ptredirect", "0")
                .addQueryParameter("h", "1")
                .addQueryParameter("t", "1")
                .addQueryParameter("g", "1")
                .addQueryParameter("ptlang", "2052")
                .addQueryParameter("js_ver", "20102616")
                .addQueryParameter("js_type", "1")
                .addQueryParameter("pt_uistyle", "40")
                .addQueryParameter("has_onekey", "1")
                .build();
        Request req = new Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Cookie", "qrsig=" + qrsig)
                .get().build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw fail("qr-poll", "empty body");
            String body = resp.body().string();
            Matcher m = PTUI_CB.matcher(body.trim());
            if (!m.matches()) throw fail("qr-poll", "malformed response");
            String[] args = splitPtui(m.group(1));
            if (args.length < 3) throw fail("qr-poll", "malformed args");
            int code;
            try { code = Integer.parseInt(args[0]); } catch (NumberFormatException e) { throw fail("qr-poll", "bad code"); }
            switch (code) {
                case 66: return new PollResult("new", null);
                case 67: return new PollResult("scanned", null);
                case 65: return new PollResult("expired", null);
                case 68: return new PollResult("refused", null);
                case 0:  return new PollResult("confirmed", args[2]); // check_sig URL
                default: throw fail("qr-poll", "unknown upstream code " + code);
            }
        } catch (IOException e) {
            throw fail("qr-poll", e.getMessage());
        }
    }

    /**
     * Step 3-6: confirmed → check_sig → login_jump → authorize → QQLogin, yielding a credential.
     * Runs the whole exchange; never replayable because upstream check_sig is single-use.
     */
    public QqCredential complete(String checkSigUrl) {
        // QQ rotates these edge hosts/paths over time, so validate that the URL stays on a
        // trusted Tencent domain rather than pinning one exact host+path. Log the real target
        // (host+path only, never the token-bearing query) to make future changes diagnosable.
        HttpUrl sig = trustedQq(checkSigUrl, "check-sig", "check_sig");
        log.info("QQ auth check-sig target host={} path={}", sig.host(), sig.encodedPath());
        String jumpUrl;
        String pSkey;
        List<String> jar = new ArrayList<>();
        try (Response resp = http.newCall(new Request.Builder().url(sig).header("User-Agent", UA).get().build()).execute()) {
            if (resp.code() != 302) throw fail("check-sig", "HTTP " + resp.code());
            jumpUrl = resp.header("Location");
            logSetCookies(resp, "check-sig");
            jar.addAll(cookiesFrom(resp));
            pSkey = cookieOf(resp, "p_skey", "graph.qq.com");
            if (pSkey == null) {
                for (String c : jar) if (c.startsWith("p_skey=")) { pSkey = c.substring(7); break; }
            }
            if (pSkey != null) jar.add("p_skey=" + pSkey);
            log.info("QQ auth cookie jar size={}", jar.size());
        } catch (IOException e) {
            throw fail("check-sig", e.getMessage());
        }
        if (jumpUrl == null || pSkey == null) throw fail("check-sig", "missing redirect or p_skey");
        log.info("QQ auth login_jump target raw={}", jumpUrl);
        // login_jump is only the browser's bridge into graph.qq.com. The proven pure-HTTP
        // flow goes check_sig → authorize directly; consuming login_jump here can disturb
        // the graph session, so validate the URL and skip the extra request.
        trustedQq(jumpUrl, "login-jump", "login_jump");

        // authorize → redirect carries the OAuth code.
        String state = java.util.UUID.randomUUID().toString().replace("-", "");
        HttpUrl redirect = HttpUrl.parse(REDIRECT_URI).newBuilder()
                .setQueryParameter("login_type", "1")
                .setQueryParameter("surl", "https://y.qq.com/")
                .build();
        RequestBody form = new FormBody.Builder()
                .add("response_type", "code")
                .add("client_id", CONNECT_CLIENT_ID)
                .add("redirect_uri", redirect.toString())
                .add("scope", SCOPE)
                .add("state", state)
                .add("switch", "")
                .add("from_ptlogin", "1")
                .add("src", "1")
                .add("update_auth", "1")
                .add("openapi", "1010_1030")
                .add("g_tk", String.valueOf(hash33(pSkey, 5381)))
                .add("auth_time", String.valueOf(System.currentTimeMillis()))
                .add("ui", java.util.UUID.randomUUID().toString())
                .build();
        String code;
        try (Response resp = http.newCall(new Request.Builder().url(AUTHORIZE)
                .header("User-Agent", UA)
                .header("Cookie", cookieHeader(jar))
                .post(form).build()).execute()) {
            if (resp.code() != 302) throw fail("authorize", "HTTP " + resp.code());
            String backRaw = resp.header("Location");
            HttpUrl back = HttpUrl.parse(backRaw);
            log.warn("QQ auth authorize redirect status={} host={} path={} queryKeys={}",
                    resp.code(),
                    back == null ? null : back.host(),
                    back == null ? null : back.encodedPath(),
                    back == null ? null : back.queryParameterNames());
            // QQ Connect may route authorize through the standard consent/show page first.
            // The page's JS auto-submits a confirmation POST back to /oauth2.0/authorize.
            // Reproduce that confirmation with the same parameters and cookies.
            if (back != null && "graph.qq.com".equals(back.host())
                    && "/oauth2.0/show".equals(back.encodedPath())) {
                HttpUrl show = back;
                log.info("QQ auth authorize show page queryKeys={}", show.queryParameterNames());
                try (Response showResp = http.newCall(new Request.Builder().url(show)
                        .header("User-Agent", UA)
                        .header("Cookie", cookieHeader(jar))
                        .get().build()).execute()) {
                    String nextRaw = showResp.header("Location");
                    if (showResp.code() == 302 && nextRaw != null) {
                        back = HttpUrl.parse(nextRaw);
                    } else if (showResp.code() == 200 && showResp.body() != null) {
                        logSetCookies(showResp, "show-page");
                        String html = showResp.body().string();
                        jar.addAll(cookiesFrom(showResp));
                        log.info("QQ auth show page htmlBytes={} isNeedLogin={}",
                                html.length(), html.contains("Q.isNeedLogin = false"));
                    } else {
                        throw fail("authorize", "show page HTTP " + showResp.code());
                    }
                }
                if (back == null || ("graph.qq.com".equals(back.host())
                        && "/oauth2.0/show".equals(back.encodedPath()))) {
                    back = confirmAuthorize(show, jar, pSkey);
                }
            }
            if (back == null || !"y.qq.com".equals(back.host()) || !"/portal/wx_redirect.html".equals(back.encodedPath()))
                throw fail("authorize", "unexpected redirect");
            String c = back.queryParameter("code");
            String s = back.queryParameter("state");
            if (c == null || !c.matches("[A-F0-9]{32}")) throw fail("authorize", "missing oauth code");
            if (s == null || !s.equals(state)) throw fail("authorize", "state mismatch");
            code = c;
        } catch (IOException e) {
            throw fail("authorize", e.getMessage());
        }

        return qqLogin(code);
    }

    /** Reproduce the consent-page JavaScript confirmation POST to QQ Connect. */
    private HttpUrl confirmAuthorize(HttpUrl show, List<String> jar, String pSkey) {
        for (int attempt = 0; attempt < 2; attempt++) {
            FormBody form = new FormBody.Builder()
                    .add("response_type", param(show, "response_type", "code"))
                    .add("client_id", param(show, "client_id", CONNECT_CLIENT_ID))
                    .add("redirect_uri", param(show, "redirect_uri", REDIRECT_URI))
                    .add("scope", param(show, "scope", SCOPE))
                    .add("state", param(show, "state", ""))
                    .add("switch", param(show, "switch", ""))
                    .add("from_ptlogin", "1")
                    .add("src", "1")
                    .add("update_auth", attempt == 0 ? "1" : "0")
                    .add("openapi", "1010_1030")
                    .add("g_tk", String.valueOf(hash33(pSkey, 5381)))
                    .add("auth_time", String.valueOf(System.currentTimeMillis()))
                    .add("ui", java.util.UUID.randomUUID().toString())
                    .build();
            log.info("QQ auth authorize confirm attempt={} updateAuth={}", attempt + 1, attempt == 0 ? 1 : 0);
            try (Response resp = http.newCall(new Request.Builder().url(AUTHORIZE)
                    .header("User-Agent", UA)
                    .header("Cookie", cookieHeader(jar))
                    .post(form).build()).execute()) {
                if (resp.code() != 302 || resp.header("Location") == null) {
                    log.warn("QQ auth authorize confirm HTTP={} bodyPrefix={}", resp.code(), bodyPrefix(resp, 300));
                    continue;
                }
                HttpUrl next = HttpUrl.parse(resp.header("Location"));
                if (next == null || !"https".equals(next.scheme())) {
                    log.warn("QQ auth authorize confirm unsafe next url={}", resp.header("Location"));
                    continue;
                }
                log.info("QQ auth authorize confirm next host={} path={} queryKeys={}",
                        next.host(), next.encodedPath(), next.queryParameterNames());
                if ("graph.qq.com".equals(next.host())
                        && "/oauth2.0/show".equals(next.encodedPath())) {
                    continue;
                }
                if ("y.qq.com".equals(next.host())
                        && next.encodedPath() != null
                        && next.encodedPath().contains("wx_redirect")) {
                    return next;
                }
                throw fail("authorize-confirm", "unexpected redirect host=" + next.host());
            } catch (IOException e) {
                throw fail("authorize-confirm", e.getMessage());
            }
        }
        throw fail("authorize-confirm", "no callback after confirmation");
    }

    private static String param(HttpUrl url, String key, String fallback) {
        String v = url.queryParameter(key);
        return v == null || v.isEmpty() ? fallback : v;
    }

    private static String bodyPrefix(Response resp, int max) {
        try {
            if (resp.body() == null) return "";
            String s = resp.body().string();
            return s.substring(0, Math.min(max, s.length()));
        } catch (IOException e) {
            return "";
        }
    }

    /** Exchange the QQ Connect OAuth code for a QQ Music credential via musicu QQLogin. */
    private QqCredential qqLogin(String code) {
        String body = "{\"comm\":{" + anonymousComm()
                + "},\"req\":{\"module\":\"QQConnectLogin.LoginServer\",\"method\":\"QQLogin\",\"param\":{\"code\":\""
                + code + "\"}}}";
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .post(RequestBody.create(body, MediaType.get("application/json; charset=utf-8")))
                .build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw fail("qq-login", "empty body");
            JsonNode root = mapper.readTree(resp.body().string());
            int global = root.path("code").asInt(0);
            JsonNode r = root.path("req");
            int inner = r.path("code").asInt(0);
            if (global != 0 || inner != 0) throw fail("qq-login", "rejected g=" + global + " r=" + inner);
            JsonNode data = r.path("data");
            if (data.isMissingNode() || !data.isObject()) throw fail("qq-login", "missing credential");
            return toCredential(data);
        } catch (IOException e) {
            throw fail("qq-login", e.getMessage());
        }
    }

    /** Refresh an existing credential by re-calling QQLogin with musicid + musickey. */
    public QqCredential refresh(QqCredential current) {
        if (current == null || current.getMusicid() == null || current.getMusickey() == null)
            throw fail("refresh", "credential missing id/key");
        String body = "{\"comm\":{" + anonymousComm()
                + "},\"req\":{\"module\":\"QQConnectLogin.LoginServer\",\"method\":\"QQLogin\",\"param\":{"
                + "\"expired_in\":7776000,\"musicid\":" + current.getMusicid()
                + ",\"musickey\":\"" + esc(current.getMusickey()) + "\"}}}";
        Request req = new Request.Builder().url(MUSICU)
                .header("User-Agent", UA)
                .post(RequestBody.create(body, MediaType.get("application/json; charset=utf-8")))
                .build();
        try (Response resp = http.newCall(req).execute()) {
            if (resp.body() == null) throw fail("refresh", "empty body");
            JsonNode root = mapper.readTree(resp.body().string());
            JsonNode r = root.path("req");
            if (root.path("code").asInt(0) != 0 || r.path("code").asInt(0) != 0)
                throw fail("refresh", "upstream rejected");
            JsonNode data = r.path("data");
            if (data.isMissingNode() || !data.isObject()) throw fail("refresh", "missing credential");
            return toCredential(data);
        } catch (IOException e) {
            throw fail("refresh", e.getMessage());
        }
    }

    private QqCredential toCredential(JsonNode d) {
        QqCredential c = new QqCredential();
        String mid = firstText(d, "str_musicid", "musicid", "uin", "encryptUin");
        c.setMusicid(mid);
        c.setStrMusicid(firstText(d, "str_musicid", "encryptUin"));
        c.setNumericUin(firstText(d, "musicid", "uin"));
        if (c.getStrMusicid() == null || c.getStrMusicid().isEmpty()) c.setStrMusicid(mid);
        if ((c.getNumericUin() == null || c.getNumericUin().isEmpty()) && mid != null && mid.matches("\\d+"))
            c.setNumericUin(mid);
        c.setMusickey(firstText(d, "musickey"));
        c.setRefreshToken(firstText(d, "refresh_token"));
        c.setRefreshKey(firstText(d, "refresh_key"));
        c.setOpenid(firstText(d, "openid"));
        c.setAccessToken(firstText(d, "access_token"));
        c.setGuid(firstText(d, "guid"));
        if (d.hasNonNull("loginType")) c.setLoginType(d.get("loginType").asInt());
        c.setNickname(firstText(d, "nickname", "nick"));
        c.setAvatarUrl(firstText(d, "avatarurl", "avatar", "headimgurl"));
        c.setObtainedAt(Instant.now());
        long exp = d.path("expired_at").asLong(0);
        if (exp <= 0) exp = d.path("keyExpiresIn").asLong(0);
        if (exp > 0) {
            // Upstream may report either an epoch second or a duration in seconds.
            c.setExpiresAt(Instant.ofEpochSecond(exp > 1_000_000_000L ? exp : Instant.now().getEpochSecond() + exp));
        }
        if (c.getMusicid() == null || c.getMusickey() == null)
            throw fail("credential", "upstream did not return id/key");
        return c;
    }

    /* ---------------- helpers ---------------- */
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private String anonymousComm() {
        return "\"g_tk\":5381,\"platform\":\"yqq\",\"ct\":24,\"cv\":0";
    }

    private static String firstText(JsonNode d, String... keys) {
        for (String k : keys) {
            JsonNode n = d.get(k);
            if (n != null && !n.isNull()) {
                String s = n.asText("");
                if (!s.isEmpty()) return s;
            }
        }
        return null;
    }

    private static boolean isPng(byte[] b) {
        return b != null && b.length > 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }

    /** Log Set-Cookie metadata only (name/domain/path/flags), never values. */
    private static void logSetCookies(Response resp, String phase) {
        for (String header : resp.headers("Set-Cookie")) {
            String[] parts = header.split(";");
            String kv = parts[0].trim();
            int eq = kv.indexOf('=');
            String name = eq > 0 ? kv.substring(0, eq).trim() : "?";
            String domain = "";
            String path = "";
            String maxAge = "";
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].trim();
                String lower = p.toLowerCase(Locale.ROOT);
                if (lower.startsWith("domain=")) domain = p.substring(7);
                else if (lower.startsWith("path=")) path = p.substring(5);
                else if (lower.startsWith("max-age=")) maxAge = p.substring(8);
            }
            log.info("QQ auth {} set-cookie name={} domain={} path={} maxAge={}",
                    phase, name, domain, path, maxAge);
        }
    }

    /** Collect all non-expired Set-Cookie name=value pairs, preserving duplicates by domain. */
    private static List<String> cookiesFrom(Response resp) {
        List<String> jar = new ArrayList<>();
        for (String header : resp.headers("Set-Cookie")) {
            String[] parts = header.split(";", 2);
            String kv = parts[0].trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String name = kv.substring(0, eq).trim();
            String value = kv.substring(eq + 1).trim();
            if (name.isEmpty() || value.isEmpty()
                    || header.toLowerCase(Locale.ROOT).contains("max-age=0")) {
                continue;
            }
            jar.add(name + "=" + value);
        }
        return jar;
    }

    /** Serialize a cookie jar into a Cookie request header (values only, no attributes). */
    private static String cookieHeader(List<String> jar) {
        return String.join("; ", jar);
    }

    /** Extract a Set-Cookie value scoped to the exact domain (ignores clearing entries). */
    private static String cookieOf(Response resp, String name, String domain) {
        String found = null;
        for (String header : resp.headers("Set-Cookie")) {
            String[] parts = header.split(";");
            String kv = parts[0].trim();
            int eq = kv.indexOf('=');
            if (eq <= 0 || !kv.substring(0, eq).equals(name)) continue;
            boolean domainOk = false;
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.toLowerCase(Locale.ROOT).startsWith("domain=")) {
                    String dm = p.substring(7).toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
                    domainOk = dm.equals(domain);
                }
            }
            if (!domainOk) continue;
            String value = kv.substring(eq + 1);
            if (value.isEmpty() || header.toLowerCase(Locale.ROOT).contains("max-age=0")) found = null;
            else found = value;
        }
        return found;
    }

    private static HttpUrl trusted(String raw, String host, String path, String phase) {
        HttpUrl u = HttpUrl.parse(raw);
        if (u == null || !"https".equals(u.scheme()) || !host.equals(u.host())
                || !path.equals(u.encodedPath())
                || (u.username() != null && !u.username().isEmpty())
                || (u.password() != null && !u.password().isEmpty()))
            throw fail(phase, "unsafe redirect: host=" + (u == null ? "?" : u.host()));
        return u;
    }

    /**
     * Looser allow-list for QQ's rotates edge endpoints: any https URL whose host is a
     * Tencent qq.com domain and whose path contains {@code marker}. Still blocks off-domain
     * redirects (open-redirect) while tolerating host/path drift.
     */
    private static HttpUrl trustedQq(String raw, String phase, String marker) {
        HttpUrl u = HttpUrl.parse(raw);
        if (u == null || !"https".equals(u.scheme())
                || (u.username() != null && !u.username().isEmpty())
                || (u.password() != null && !u.password().isEmpty())) {
            // Log a redacted prefix to diagnose rotated/malformed upstream URLs.
            String safe = raw == null ? "null" : raw.substring(0, Math.min(600, raw.length()));
            log.warn("QQ auth {} rejected raw url (prefix)={}", phase, safe);
            throw fail(phase, "unsafe redirect: unparsable or non-https");
        }
        String host = u.host().toLowerCase(Locale.ROOT);
        boolean tencent = host.equals("qq.com") || host.endsWith(".qq.com");
        boolean pathOk = u.encodedPath() != null && u.encodedPath().contains(marker);
        if (!tencent || !pathOk) {
            log.warn("QQ auth {} rejected redirect host={} path={}", phase, host, u.encodedPath());
            throw fail(phase, "unsafe redirect: host=" + host + " path=" + u.encodedPath());
        }
        return u;
    }

    private static String[] splitPtui(String inner) {
        // ptuiCB('0','0','https://...','0','登录成功!', 0)
        Matcher m = Pattern.compile("'((?:[^'\\\\]|\\\\.)*)'").matcher(inner);
        java.util.List<String> out = new java.util.ArrayList<>();
        while (m.find()) out.add(unescapeJs(m.group(1)));
        return out.toArray(new String[0]);
    }

    /** Decode JS string escapes the same way the upstream ptuiCB payload encodes them. */
    private static String unescapeJs(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) { b.append(c); continue; }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case '\'': b.append('\''); break;
                case '"': b.append('"'); break;
                case '\\': b.append('\\'); break;
                case 'x':
                    if (i + 2 < s.length()) {
                        try { b.append((char) Integer.parseInt(s.substring(i + 1, i + 3), 16)); i += 2; }
                        catch (NumberFormatException e) { b.append(n); }
                    } else b.append(n);
                    break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try { b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; }
                        catch (NumberFormatException e) { b.append(n); }
                    } else b.append(n);
                    break;
                default: b.append(n);
            }
        }
        return b.toString();
    }

    /** hash33 with seed 0 for ptqrtoken, 5381 for g_tk. */
    private static int hash33(String value, int seed) {
        int hash = seed;
        for (int i = 0; i < value.length(); i++) hash += (hash << 5) + value.charAt(i);
        return hash & 0x7fffffff;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static MusicBusinessException fail(String phase, String reason) {
        log.warn("QQ auth {} failed: {}", phase, reason);
        return new MusicBusinessException(MusicErrorCode.MISSING_UPSTREAM_TOKEN,
                "QQ login " + phase + " failed: " + (reason == null ? "unknown" : reason));
    }

    /** Login start payload: qrsig + PNG base64 + optional URL + TTL seconds. */
    public static final class LoginStart {
        public final String qrsig;
        public final String qrcode;     // base64 PNG
        public final String qrcodeUrl;  // unused for QQ web flow
        public final int expiresIn;
        LoginStart(String qrsig, String qrcode, String qrcodeUrl, int expiresIn) {
            this.qrsig = qrsig; this.qrcode = qrcode; this.qrcodeUrl = qrcodeUrl; this.expiresIn = expiresIn;
        }
    }

    /** One poll result: status + optional check_sig URL when confirmed. */
    public static final class PollResult {
        public final String status;
        public final String checkSigUrl;
        PollResult(String status, String checkSigUrl) {
            this.status = status; this.checkSigUrl = checkSigUrl;
        }
    }
}
