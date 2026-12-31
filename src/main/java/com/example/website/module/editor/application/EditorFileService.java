package com.example.website.module.editor.application;

import com.example.website.common.BusinessException;
import com.example.website.module.assets.application.R2ImageClient;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

@RequiredArgsConstructor
class EditorFileService {

    private final R2ImageClient r2ImageClient;

    // ================================================================== 上传
    Map<String, Object> upload(Long userId, String dataUrl, boolean audio, String fileDir, String publicBase) {
        String pattern = audio
                ? "^data:audio/(mpeg|mp3|wav|ogg|mp4|x-wav);base64,(.+)$"
                : "^data:image/(png|jpeg|jpg|gif|webp|svg\\+xml);base64,(.+)$";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern, java.util.regex.Pattern.CASE_INSENSITIVE).matcher(dataUrl == null ? "" : dataUrl);
        if (!m.matches()) throw new BusinessException(400, audio ? "仅支持 audio dataUrl" : "仅支持图片 dataUrl");
        String mime = m.group(1).toLowerCase();
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(m.group(2)); }
        catch (IllegalArgumentException e) { throw new BusinessException(400, "文件内容无效"); }
        long limit = audio ? 12L * 1024 * 1024 : 5L * 1024 * 1024;
        if (bytes.length > limit) throw new BusinessException(413, audio ? "音频不能超过 12MB" : "图片不能超过 5MB");
        String ext;
        if (audio) {
            Map<String, String> map = new HashMap<>();
            map.put("mpeg", "mp3"); map.put("mp3", "mp3"); map.put("wav", "wav");
            map.put("x-wav", "wav"); map.put("ogg", "ogg"); map.put("mp4", "m4a");
            ext = map.getOrDefault(mime, "mp3");
        } else {
            Map<String, String> map = new HashMap<>();
            map.put("jpeg", "jpg"); map.put("svg+xml", "svg");
            ext = map.getOrDefault(mime, mime);
        }
        String name = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "." + ext;
        String url;
        if (audio) {
            // 音频仍落本地磁盘（走 /api/public/editor/files 读取，media.js 另有一套 R2 音频通道）
            try {
                Path dir = Paths.get(fileDir);
                Files.createDirectories(dir);
                Files.write(dir.resolve(name), bytes);
            } catch (IOException | InvalidPathException | SecurityException | UnsupportedOperationException
                     | NullPointerException e) {
                throw new BusinessException(500, "文件保存失败");
            }
            url = publicBase + "/files/" + name;
        } else {
            // 图片走自建 CF R2 图床，返回匿名可读外链
            url = r2ImageClient.upload(Base64.getEncoder().encodeToString(bytes), "image/" + mime);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("url", url);
        r.put("name", name);
        return r;
    }

    /** 公开文件读取 */
    byte[] readFile(String name, String fileDir) {
        if (!name.matches("[A-Za-z0-9]{36}\\.(png|jpg|gif|webp|svg|mp3|wav|ogg|m4a)")) {
            throw new BusinessException(404, "文件不存在");
        }
        try {
            Path p = Paths.get(fileDir).resolve(name).normalize();
            if (!Files.exists(p)) throw new BusinessException(404, "文件不存在");
            return Files.readAllBytes(p);
        } catch (IOException | InvalidPathException | SecurityException | UnsupportedOperationException
                 | NullPointerException e) {
            throw new BusinessException(404, "文件不存在");
        }
    }

    String fileContentType(String name) {
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        Map<String, String> map = new HashMap<>();
        map.put("png", "image/png"); map.put("jpg", "image/jpeg"); map.put("gif", "image/gif");
        map.put("webp", "image/webp"); map.put("svg", "image/svg+xml");
        map.put("mp3", "audio/mpeg"); map.put("wav", "audio/wav"); map.put("ogg", "audio/ogg"); map.put("m4a", "audio/mp4");
        return map.getOrDefault(ext, "application/octet-stream");
    }
}
