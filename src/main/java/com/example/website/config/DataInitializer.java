package com.example.website.config;

import com.example.website.module.navigation.domain.Category;
import com.example.website.module.navigation.domain.NavLink;
import com.example.website.module.settings.domain.SysConfig;
import com.example.website.module.identity.domain.User;
import com.example.website.module.navigation.infrastructure.persistence.CategoryRepository;
import com.example.website.module.navigation.infrastructure.persistence.NavLinkRepository;
import com.example.website.module.settings.infrastructure.persistence.SysConfigRepository;
import com.example.website.module.identity.infrastructure.persistence.UserRepository;
import com.example.website.module.ai.application.AiConversationService;
import com.example.website.module.images.application.ImageService;
import com.example.website.module.settings.application.SysConfigService;
import com.example.website.module.content.application.WechatOfficialAccountClient;
import com.example.website.module.content.application.WebSearchService;
import com.example.website.module.music.application.TuneFreeAuthService;
import com.example.website.module.music.application.MusicPlaybackService;
import com.example.website.module.reading.application.ImportedBookSourceReader;
import com.example.website.module.reading.domain.UserBookSource;
import com.example.website.module.reading.infrastructure.persistence.UserBookSourceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class DataInitializer implements CommandLineRunner {

    private static final String LEGACY_NAV_MIGRATION_FLAG = "migration.legacyNav.done";
    private static final Set<String> OBSOLETE_CONFIG_KEYS = new HashSet<>(Arrays.asList(
            "image.upload.dir",
            "image.persist.remote-url-mode",
            "music.tunefree.udid",
            "content.autopilot.dedupDays",
            "content.evidence.maxQueries",
            "content.evidence.perQuery",
            "content.review.minScore",
            "content.review.maxRevisions",
            "oreate.proxy.url",
            "oreate.proxy.apiKey",
            "content.cover.fallback.enabled",
            "content.cover.fallback.url",
            "content.cover.fallback.model",
            "content.cover.fallback.ratio",
            "content.cover.fallback.resolution",
            "image.gofile.url",
            "image.gofile.token"
    ));

    private final UserRepository userRepository;
    private final CategoryRepository categoryRepository;
    private final NavLinkRepository navLinkRepository;
    private final SysConfigRepository sysConfigRepository;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties props;
    private final SysConfigService configService;
    private final UserBookSourceRepository userBookSourceRepository;
    private final ObjectMapper objectMapper;

    @Override
    public void run(String... args) {
        User admin = seedAdmin();
        deleteObsoleteConfigs();
        seedAllConfigs();
        migrateLegacyNavigationData(admin.getId());
        seedBuiltinBookSources();
    }

    /**
     * Site-wide built-in book sources use the reserved system user id so every
     * signed-in user can discover and read from them without importing anything.
     * Sources are standard 阅读 App book-source JSON shipped as a classpath resource
     * (reading/builtin-sources.json), seeded idempotently — a matching source key is
     * left untouched so a user's own override always wins. The engine
     * (ImportedBookSourceReader) executes the standard DSL directly.
     */
    private void seedBuiltinBookSources() {
        int seeded = 0;
        try {
            // 品书斋：native 规则格式，已完整验证搜索/目录/正文链路，作为第一内置源
            seeded += seedOne("sys-pinshuzhai", "品书斋（内置）", "https://www.pinshuzhai.com", builtinPinshuzhaiDefinition());

            ClassPathResource resource = new ClassPathResource("reading/builtin-sources.json");
            if (resource.exists()) {
                JsonNode sources = objectMapper.readTree(resource.getInputStream());
                if (sources.isArray()) {
                    for (JsonNode node : sources) {
                        String name = node.path("bookSourceName").asText("").trim();
                        String url = node.path("bookSourceUrl").asText("").trim();
                        if (name.isEmpty() || url.isEmpty()) continue;
                        java.net.URI uri = java.net.URI.create(url);
                        String host = uri.getHost();
                        if (host == null) continue;
                        String key = "sys-" + host.replaceFirst("^www\\.", "");
                        seeded += seedOne(key, name + "（内置）", url, objectMapper.writeValueAsString(node));
                    }
                }
            }
            log.info("Built-in book sources ready, seeded {} new (total available in catalog)", seeded);
        } catch (Exception ex) {
            log.warn("Failed to seed built-in book sources: {}", ex.getMessage());
        }
    }

    private int seedOne(String key, String name, String url, String definitionJson) {
        if (userBookSourceRepository.findByUserIdAndSourceKey(ImportedBookSourceReader.SYSTEM_USER_ID, key).isPresent()) {
            return 0;
        }
        UserBookSource source = new UserBookSource();
        source.setUserId(ImportedBookSourceReader.SYSTEM_USER_ID);
        source.setSourceKey(key);
        source.setSourceName(name);
        source.setSourceUrl(url);
        source.setSourceType("book");
        source.setEnabled(true);
        source.setStatus("ready");
        source.setMessage("系统内置书源 · 标准阅读规则");
        source.setDefinitionJson(definitionJson);
        userBookSourceRepository.save(source);
        log.info("Seeded built-in book source: {} ({})", key, name);
        return 1;
    }

    private String builtinPinshuzhaiDefinition() throws Exception {
        Map<String, Object> search = new LinkedHashMap<>();
        search.put("bookList", ".catdanlist ul li");
        search.put("bookName", ".bookinfo h4 a");
        search.put("bookUrl", ".bookinfo h4 a@href");
        search.put("bookAuthor", ".bookinfo .author");
        search.put("bookIntro", ".bookinfo p");
        search.put("bookKind", ".bookinfo .cats a");
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", ".info h1, h1");
        info.put("author", ".info .author, .author");
        info.put("coverUrl", ".info img@src, .bookimg img@src");
        info.put("intro", ".docspt");
        info.put("category", ".catb a");
        info.put("lastChapter", ".newzxzj .zjlist a");
        Map<String, Object> toc = new LinkedHashMap<>();
        toc.put("chapterList", ".newzxzj .zjlist a");
        toc.put("chapterName", ".newzxzj .zjlist a");
        toc.put("chapterUrl", ".newzxzj .zjlist a@href");
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("content", "#chapter");
        content.put("title", "#chapter h1, h1");
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("searchUrl", "https://www.pinshuzhai.com/page/{{page}}?s={{key}}");
        definition.put("ruleSearch", search);
        definition.put("ruleBookInfo", info);
        definition.put("ruleToc", toc);
        definition.put("ruleContent", content);
        return objectMapper.writeValueAsString(definition);
    }

    private void deleteObsoleteConfigs() {
        List<SysConfig> obsolete = sysConfigRepository.findAllByOrderByConfigKeyAsc().stream()
                .filter(config -> OBSOLETE_CONFIG_KEYS.contains(config.getConfigKey()))
                .collect(Collectors.toList());
        if (obsolete.isEmpty()) {
            return;
        }
        sysConfigRepository.deleteAll(obsolete);
        log.info("Deleted {} obsolete sys_config rows", obsolete.size());
    }

    private User seedAdmin() {
        String username = props.getAdmin().getDefaultUsername();
        User existing = userRepository.findByUsername(username).orElse(null);
        if (existing != null) {
            return existing;
        }
        User admin = new User();
        admin.setUsername(username);
        admin.setEmail("10000@qq.com");
        admin.setPassword(passwordEncoder.encode(props.getAdmin().getDefaultPassword()));
        admin.setRole(User.ROLE_ADMIN);
        User saved = userRepository.save(admin);
        log.warn("Seeded default admin user '{}'. Change password via POST /api/user/change-password.", username);
        return saved;
    }

    private void seedAllConfigs() {
        List<SeedEntry> entries = collectSeedEntries();
        Set<String> existing = sysConfigRepository.findAllByOrderByConfigKeyAsc().stream()
                .map(SysConfig::getConfigKey)
                .collect(Collectors.toSet());

        List<SysConfig> toInsert = new ArrayList<>();
        for (SeedEntry e : entries) {
            if (existing.contains(e.key)) continue;
            SysConfig row = new SysConfig();
            row.setConfigKey(e.key);
            row.setConfigValue(e.value);
            row.setDescription(e.description);
            toInsert.add(row);
        }
        if (!toInsert.isEmpty()) {
            sysConfigRepository.saveAll(toInsert);
            log.info("Seeded {} sys_config rows", toInsert.size());
        }
    }

    private List<SeedEntry> collectSeedEntries() {
        List<SeedEntry> all = new ArrayList<>();
        all.add(new SeedEntry(MusicPlaybackService.CFG_RESOLVER_PRIMARY,
                MusicPlaybackService.DEFAULT_RESOLVER_PRIMARY,
                "音乐主解析源：default（现有解析优先，DL 备选）或 dl74520（DL 优先，现有解析备选）。"));
        all.add(new SeedEntry(ImageService.CFG_BASE_URL,
                "https://wisart.kuaileshifu.com/v1/images/generations",
                "Upstream image generation API endpoint."));
        all.add(new SeedEntry(ImageService.CFG_API_KEY,
                "",
                "Bearer API key for image generation; replace via admin config API."));
        all.add(new SeedEntry(ImageService.CFG_MODEL,
                "gpt-image-2",
                "Model name passed to upstream image API."));
        all.add(new SeedEntry(ImageService.CFG_EDIT_BASE_URL,
                "",
                "Optional upstream image edits endpoint. Leave empty to derive /images/edits from image.api.baseUrl."));

        all.add(new SeedEntry(AiConversationService.CFG_BASE_URL,
                "https://fufu.iqach.top/v1",
                "Base URL of the upstream AI chat API. /chat/completions is appended automatically."));
        all.add(new SeedEntry(AiConversationService.CFG_API_KEY,
                "",
                "Optional bearer API key for upstream AI chat."));
        all.add(new SeedEntry(AiConversationService.CFG_DEFAULT_MODEL,
                "mimo-v2.5-pro",
                "Default model used for new AI conversations."));
        all.add(new SeedEntry(AiConversationService.CFG_DEFAULT_AUDIO_MODEL,
                "mimo-v2.5-tts",
                "Default TTS model used when a reply requests audio playback."));
        all.add(new SeedEntry(AiConversationService.CFG_MODELS,
                "mimo-v2.5-pro,mimo-v2.5,mimo-v2.5-tts,mimo-v2.5-tts-voicedesign,"
                        + "mimo-v2.5-tts-voiceclone,mimo-v2-pro,mimo-v2-flash,mimo-v2-omni,mimo-v2-tts",
                "Comma-separated list of supported upstream AI models."));

        all.add(new SeedEntry(WechatOfficialAccountClient.CFG_APP_ID, "",
                "WeChat Official Account AppID."));
        all.add(new SeedEntry(WechatOfficialAccountClient.CFG_APP_SECRET, "",
                "WeChat Official Account AppSecret."));
        all.add(new SeedEntry(WechatOfficialAccountClient.CFG_AUTHOR, "",
                "Default author used for WeChat drafts."));
        all.add(new SeedEntry(WechatOfficialAccountClient.CFG_SOURCE_URL, "",
                "Default original-content URL used for WeChat drafts."));
        all.add(new SeedEntry("wechat.coverMediaId", "",
                "Default WeChat cover material media_id."));
        all.add(new SeedEntry("wechat.freePublishEnabled", "false",
                "Whether the account supports one-click free publishing."));

        all.add(new SeedEntry(WebSearchService.CFG_PROVIDER, "tavily",
                "Evidence search provider: tavily or serper."));
        all.add(new SeedEntry(WebSearchService.CFG_BASE_URL, "",
                "Optional evidence search API endpoint override."));
        all.add(new SeedEntry(WebSearchService.CFG_API_KEY, "",
                "API key for evidence-backed web search."));

        all.add(new SeedEntry(TuneFreeAuthService.CFG_ACCOUNT, "",
                "TuneFreeNext account."));
        all.add(new SeedEntry(TuneFreeAuthService.CFG_PASSWORD, "",
                "TuneFreeNext password."));
        all.add(new SeedEntry(com.example.website.module.music.application.MusicService.CFG_PLAY_RESOLVER_ORDER,
                com.example.website.module.music.application.MusicService.DEFAULT_PLAY_RESOLVER_ORDER,
                "Ordered playback resolvers: primary, qq_text, cross_source."));
        all.add(new SeedEntry(com.example.website.module.music.application.MusicService.CFG_CROSS_SOURCE_ORDER,
                com.example.website.module.music.application.MusicService.DEFAULT_CROSS_SOURCE_ORDER,
                "Ordered sources used when matching a playable copy on another platform."));
        all.add(new SeedEntry(com.example.website.module.music.application.QqTextFallbackClient.CFG_API_KEY, "",
                "API key for QQ text playback fallback. Empty disables only that resolver."));

        // Content factory autopilot: unattended topic -> write -> WeChat draft pipeline.
        all.add(new SeedEntry("content.autopilot.enabled", "false",
                "Master switch for the unattended content pipeline. Set true to start auto-producing drafts."));
        all.add(new SeedEntry("content.autopilot.userId", "",
                "User id the autopilot produces articles for. Blank disables the pilot even when enabled."));
        all.add(new SeedEntry("content.autopilot.times", "08:00,12:30,20:00",
                "Comma-separated HH:mm daily slots at which the autopilot produces one article each."));
        all.add(new SeedEntry("content.autopilot.categories", "科技 / 互联网,教育 / 职场,财政金融",
                "Comma-separated columns rotated across the daily slots by slot index."));
        all.add(new SeedEntry("content.autopilot.autoPublish", "false",
                "Attempt WeChat API group-send after drafting. Requires a verified service account with freepublish."));
        all.add(new SeedEntry("content.autopilot.generateCover", "true",
                "Whether the autopilot generates a cover image for each article."));

        // Content factory quality pipeline (TrendPublish core): editorial decision -> evidence
        // completion -> article plan -> write -> quality review + at-most-one directed revision.
        // Every stage is best-effort and independently switchable; all keys read at runtime.
        all.add(new SeedEntry("content.decision.enabled", "true",
                "Editorial decision: let the editor pick one topic from live hot topics with rationale. Set false to keep blind single-pick."));
        // Evidence completion needs a web search key (content.search.apiKey, provider content.search.provider).
        // No seed row: add these keys manually via the admin config API to enable evidence-backed writing.
        all.add(new SeedEntry(com.example.website.module.content.application.EvidenceService.CFG_ENABLED, "true",
                "Evidence completion master switch. Effective only when a search API key is set."));
        all.add(new SeedEntry(com.example.website.module.content.application.ArticlePlanService.CFG_ENABLED, "true",
                "Article plan: draft a structured outline before writing. Set false to let the writer self-structure."));
        all.add(new SeedEntry(com.example.website.module.content.application.ArticleReviewService.CFG_ENABLED, "true",
                "Quality review: score the draft and gate revision. Set false to skip review entirely."));

        return all;
    }

    private void migrateLegacyNavigationData(Long adminUserId) {
        if (configService.getValue(LEGACY_NAV_MIGRATION_FLAG).filter("true"::equals).isPresent()) {
            return;
        }

        List<Category> legacyCategories = categoryRepository.findByUserIdIsNullOrderByIdAsc();
        if (!legacyCategories.isEmpty()) {
            legacyCategories.forEach(category -> category.setUserId(adminUserId));
            categoryRepository.saveAll(legacyCategories);
            log.warn("Migrated {} legacy categories to admin user {}", legacyCategories.size(), adminUserId);
        }

        List<NavLink> legacyLinks = navLinkRepository.findByUserIdIsNullOrderByIdAsc();
        if (!legacyLinks.isEmpty()) {
            java.util.Map<Long, Long> categoryOwners = categoryRepository.findAllById(
                            legacyLinks.stream()
                                    .map(NavLink::getCategoryId)
                                    .collect(Collectors.toSet()))
                    .stream()
                    .filter(category -> category.getUserId() != null)
                    .collect(Collectors.toMap(Category::getId, Category::getUserId));
            legacyLinks.forEach(link -> link.setUserId(
                    categoryOwners.getOrDefault(link.getCategoryId(), adminUserId)
            ));
            navLinkRepository.saveAll(legacyLinks);
            log.warn("Migrated {} legacy links to admin user {}", legacyLinks.size(), adminUserId);
        }

        configService.upsertByKey(LEGACY_NAV_MIGRATION_FLAG, "true",
                "Marks that legacy null-user nav data has been migrated.");
    }

    private static final class SeedEntry {
        final String key;
        final String value;
        final String description;

        SeedEntry(String key, String value, String description) {
            this.key = key;
            this.value = value;
            this.description = description;
        }
    }
}
