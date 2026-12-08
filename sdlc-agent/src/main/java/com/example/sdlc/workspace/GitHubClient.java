package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub REST 客户端。只做三件事：确保仓库存在、建 PR、查 PR。
 *
 * token 只从环境变量读，不落配置文件、不进日志。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class GitHubClient {

    private static final Logger log = LoggerFactory.getLogger(GitHubClient.class);
    private static final String API = "https://api.github.com";
    private static final Pattern OWNER_REPO = Pattern.compile("github\\.com[:/]([^/]+)/([^/.]+)");

    /**
     * 模板占位符。.env.example / .env.local 里预填的假 token 必须视为未配置，
     * 否则 configured() 会返回 true，进而拿假凭证打 /user 得到 401，
     * 报出「无法确定 GitHub 仓库」这种误导性错误。
     */
    private static final Pattern PLACEHOLDER_TOKEN = Pattern.compile(
            "(?i)^(replace[-_]?me|your[-_]?(github[-_]?)?token|changeme|change[-_]?me|"
                    + "xxx+|placeholder|todo|<[^>]+>|\\$\\{[^}]+\\}|"
                    + "ghp_(xxx+|0+|example)|github_pat_(xxx+|0+|example))$");

    /** 包可见，便于单测覆盖各类占位写法 */
    static boolean isPlaceholderToken(String raw) {
        if (raw == null) return true;
        String t = raw.trim();
        return t.isEmpty() || PLACEHOLDER_TOKEN.matcher(t).matches();
    }

    private final WriteProperties props;
    private final JsonMapper jsonMapper;
    private final Path mainRepo;
    private final HttpClient http;

    public GitHubClient(WriteProperties props, JsonMapper jsonMapper,
                        @Value("${app.repository.root:${user.dir}}") String repositoryRoot) {
        this.props = props;
        this.jsonMapper = jsonMapper;
        this.mainRepo = Paths.get(repositoryRoot).toAbsolutePath().normalize();
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public record PullRequest(String url, int number, String head) {
    }

    /** 配置或 remote 里能解析出 owner/repo 且 token 可用 */
    public boolean configured() {
        String token = token();
        if (token == null || token.isBlank()) return false;
        String[] rr = resolveRepo();
        return rr != null && !rr[0].isBlank() && !rr[1].isBlank();
    }

    /** 仓库不存在时创建私有仓库，已存在则直接返回，幂等 */
    public void ensureRepository() {
        String[] rr = requireRepo();
        HttpResponse<String> get = send(HttpRequest.newBuilder()
                .uri(URI.create(API + "/repos/" + rr[0] + "/" + rr[1]))
                .GET());
        if (get.statusCode() == 200) {
            return;
        }
        if (get.statusCode() != 404) {
            throw new WorkspaceException("检查仓库失败: HTTP " + get.statusCode() + " " + brief(get.body()));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", rr[1]);
        payload.put("private", true);
        payload.put("description", "由 sdlc-agent 自动创建");
        // 必须有初始提交，否则空仓库没有默认分支，PR 会因为 base 不存在而 422
        payload.put("auto_init", true);

        HttpResponse<String> created = send(HttpRequest.newBuilder()
                .uri(URI.create(API + "/user/repos"))
                .POST(body(payload)));
        if (created.statusCode() != 201) {
            throw new WorkspaceException("创建仓库失败: HTTP " + created.statusCode() + " " + brief(created.body()));
        }
        log.info("已创建 GitHub 仓库 {}/{}", rr[0], rr[1]);
    }

    public PullRequest createPullRequest(String head, String base, String title, String body) {
        String[] rr = requireRepo();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("head", head);
        payload.put("base", base);
        payload.put("body", body == null ? "" : body);

        HttpResponse<String> resp = send(HttpRequest.newBuilder()
                .uri(URI.create(API + "/repos/" + rr[0] + "/" + rr[1] + "/pulls"))
                .POST(body(payload)));

        if (resp.statusCode() == 422) {
            throw WorkspaceException.rejected(
                    "创建 PR 被拒绝（422）：通常是没有新提交，或 head 分支未推送。" + brief(resp.body()));
        }
        if (resp.statusCode() != 201) {
            throw new WorkspaceException("创建 PR 失败: HTTP " + resp.statusCode() + " " + brief(resp.body()));
        }

        Map<?, ?> json = jsonMapper.readValue(resp.body(), Map.class);
        String url = String.valueOf(json.get("html_url"));
        int number = json.get("number") instanceof Number n ? n.intValue() : 0;
        log.info("已创建 PR #{} {}", number, url);
        return new PullRequest(url, number, head);
    }

    /** 从配置、git remote 或 token 对应的用户解析 owner/repo */
    public String[] resolveRepo() {
        String owner = props.getGit().getGithubOwner();
        String repo = props.getGit().getGithubRepo();
        if (!owner.isBlank() && !repo.isBlank()) {
            return new String[]{owner, repo};
        }

        GitCommand.Result r = GitCommand.run(mainRepo, "remote", "get-url", props.getGit().getRemote());
        if (r.ok()) {
            Matcher m = OWNER_REPO.matcher(r.output().trim());
            if (m.find()) {
                return new String[]{m.group(1), m.group(2)};
            }
        }

        // owner 不用问用户：token 调 /user 就能拿到
        if (repo.isBlank()) {
            return null;
        }
        if (owner.isBlank()) {
            owner = ownerFromToken();
        }
        return (owner == null || owner.isBlank()) ? null : new String[]{owner, repo};
    }

    private volatile String cachedOwner;

    private String ownerFromToken() {
        if (cachedOwner != null) {
            return cachedOwner;
        }
        try {
            HttpResponse<String> r = send(HttpRequest.newBuilder()
                    .uri(URI.create(API + "/user"))
                    .GET());
            if (r.statusCode() != 200) {
                return null;
            }
            Map<?, ?> json = jsonMapper.readValue(r.body(), Map.class);
            Object login = json.get("login");
            if (login == null) {
                return null;
            }
            cachedOwner = String.valueOf(login);
            return cachedOwner;
        } catch (RuntimeException e) {
            log.warn("无法从 token 解析 GitHub 用户: {}", e.getMessage());
            return null;
        }
    }

    public String remoteUrl() {
        GitCommand.Result r = GitCommand.run(mainRepo, "remote", "get-url", props.getGit().getRemote());
        return r.ok() ? r.output().trim() : "";
    }

    private String[] requireRepo() {
        String[] rr = resolveRepo();
        if (rr == null) {
            throw WorkspaceException.rejected(
                    "无法确定 GitHub 仓库：请配置 app.agent.write.git.github-repo（仓库名），"
                            + "并确保环境变量 " + props.getGit().getTokenEnv()
                            + " 里的 token 可用（owner 会从 token 自动解析）；"
                            + "或为 git 添加名为 " + props.getGit().getRemote() + " 的远程仓库");
        }
        return rr;
    }

    private String token() {
        return usableToken();
    }

    /** 可用的 token：未设置、空白或仍是模板占位符时返回 null */
    public String usableToken() {
        String v = System.getenv(props.getGit().getTokenEnv());
        return isPlaceholderToken(v) ? null : v.trim();
    }

    /** 请求前取 token，区分「没设」和「还是占位符」，给出可操作的报错 */
    private String requireToken() {
        String v = System.getenv(props.getGit().getTokenEnv());
        if (v == null || v.trim().isEmpty()) {
            throw WorkspaceException.rejected(
                    "未找到 GitHub token：请设置环境变量 " + props.getGit().getTokenEnv());
        }
        if (isPlaceholderToken(v)) {
            throw WorkspaceException.rejected(
                    props.getGit().getTokenEnv() + " 仍是模板占位符（" + v.trim()
                            + "），请替换成真实 token 后再试；见 sdlc-agent/.env.example");
        }
        return v.trim();
    }

    private HttpRequest.BodyPublisher body(Object payload) {
        return HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(payload), StandardCharsets.UTF_8);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) {
        String token = requireToken();
        HttpRequest request = builder
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("Content-Type", "application/json")
                .header("User-Agent", "sdlc-agent")
                .timeout(Duration.ofSeconds(30))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new WorkspaceException("调用 GitHub API 失败: " + e.getMessage());
        }
    }

    private static String brief(String body) {
        if (body == null) return "";
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }
}
