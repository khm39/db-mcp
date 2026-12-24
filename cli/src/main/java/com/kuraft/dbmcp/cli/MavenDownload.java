package com.kuraft.dbmcp.cli;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.DependencyCollectionContext;
import org.eclipse.aether.collection.DependencySelector;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.Proxy;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;
import org.eclipse.aether.util.repository.SimpleResolutionErrorPolicy;
import org.eclipse.aether.util.graph.visitor.PreorderNodeListGenerator;

/** Mavenのリポジトリからjarを取る。チェックサムが合わないもの、ないものは使わない。 */
final class MavenDownload implements AutoCloseable {
    private static final int TRIES = 3;

    private final RepositorySystem system = new RepositorySystemSupplier().get();
    private final Path cache;
    private final RemoteRepository repository;
    private final String repositoryUrl;
    private final Proxy proxy = proxy();

    record Found(List<Artifact> artifacts, String license, String licenseUrl) {}

    MavenDownload(String repositoryUrl, Path cache) {
        this.repositoryUrl = repositoryUrl.endsWith("/") ? repositoryUrl : repositoryUrl + "/";
        this.cache = cache;
        RemoteRepository.Builder b = new RemoteRepository.Builder("central", "default", this.repositoryUrl)
                .setPolicy(new RepositoryPolicy(true, RepositoryPolicy.UPDATE_POLICY_ALWAYS, RepositoryPolicy.CHECKSUM_POLICY_FAIL));
        if (proxy != null) b.setProxy(proxy);
        this.repository = b.build();
    }

    /** 1つのセッションは、取れなかったことを覚えてしまう。やり直しが効くように、試すたびに作る。 */
    private CloseableSession session() {
        return new SessionBuilderSupplier(system).get()
                .withLocalRepositoryBaseDirectories(cache)
                .setSystemProperties(System.getProperties())
                .setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_FAIL)
                // jarの説明書きが指す、別の入手元へは行かない。
                .setIgnoreArtifactDescriptorRepositories(true)
                // 説明ファイル（POM）が取れないときに、一緒に要るjarを黙って抜かさない。
                .setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(false, false))
                .setDependencySelector(NEEDED)
                .setResolutionErrorPolicy(new SimpleResolutionErrorPolicy(false, false))
                .setConfigProperty("aether.connector.connectTimeout", 20_000)
                .setConfigProperty("aether.connector.requestTimeout", 60_000)
                .setUpdatePolicy(RepositoryPolicy.UPDATE_POLICY_ALWAYS)
                .build();
    }

    /** 動かすのに要るjarだけをたどる。任意の部品（クラウドの認証など）と試験用は、その先も調べない。 */
    private static final DependencySelector NEEDED = new DependencySelector() {
        @Override public boolean selectDependency(Dependency d) {
            return !d.isOptional() && !d.getScope().equals("test") && !d.getScope().equals("provided") && !d.getScope().equals("system");
        }
        @Override public DependencySelector deriveChildSelector(DependencyCollectionContext context) { return this; }
    };

    private interface Try<T> { T run() throws Exception; }

    /** 入手元がアクセスの回数を制限すると、あるはずのファイルに404や429が返る。間を空けて、少しだけやり直す。 */
    private static <T> T retry(String what, Try<T> work) throws IOException {
        Exception last = null;
        for (int i = 0; i < TRIES; i++) {
            try {
                if (i > 0) Thread.sleep(2000L * i);
                return work.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("止められました");
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException(what + "に失敗しました: " + last.getMessage()
                + "\n名前と版が正しければ、入手元がアクセスの回数を制限しているかもしれません。時間を空けて、もう一度試してください", last);
    }

    /** 本体のjarと、一緒に要るjar。先頭が本体。jarはまだ取らない。 */
    Found find(String group, String artifact, String version) throws IOException {
        Artifact root = new DefaultArtifact(group, artifact, "jar", version);
        return retry("情報の取得", () -> { try (CloseableSession session = session()) {
            Map<String, Object> p = system.readArtifactDescriptor(session, new ArtifactDescriptorRequest(root, List.of(repository), null)).getProperties();
            CollectRequest request = new CollectRequest(new Dependency(root, "runtime"), List.of(repository));
            PreorderNodeListGenerator nodes = new PreorderNodeListGenerator();
            system.collectDependencies(session, request).getRoot().accept(nodes);
            List<Artifact> list = new ArrayList<>();
            for (DependencyNode n : nodes.getNodes()) if (n.getArtifact().getExtension().equals("jar")) list.add(n.getArtifact());
            return new Found(list, (String) p.get("license.0.name"), (String) p.get("license.0.url"));
        } });
    }

    Path download(Artifact a) throws IOException {
        return retry(a.getArtifactId() + " のダウンロード", () -> { try (CloseableSession session = session()) {
            return system.resolveArtifact(session, new ArtifactRequest(a, List.of(repository), null)).getArtifact().getPath();
        } });
    }

    /** jarの大きさ。分からなければ -1。 */
    long size(Artifact a) {
        String url = repositoryUrl + a.getGroupId().replace('.', '/') + "/" + a.getArtifactId() + "/" + a.getVersion() + "/" + a.getArtifactId() + "-" + a.getVersion() + ".jar";
        if (!url.startsWith("http")) { // file:///… の入手元。HTTPでは尋ねられない
            try {
                return Files.size(Path.of(URI.create(url)));
            } catch (IOException | RuntimeException e) {
                return -1;
            }
        }
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL);
        if (proxy != null) b.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(proxy.getHost(), proxy.getPort())));
        try (HttpClient client = b.build()) {
            return retry("大きさの確認", () -> {
                HttpResponse<Void> r = client.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode());
                return r.headers().firstValueAsLong("content-length").orElse(-1);
            });
        } catch (IOException | IllegalArgumentException e) {
            return -1;
        }
    }

    /** Javaの設定、なければ環境変数 HTTPS_PROXY のプロキシ。 */
    private static Proxy proxy() {
        String host = System.getProperty("https.proxyHost");
        if (host != null && !host.isBlank()) return new Proxy(Proxy.TYPE_HTTP, host, Integer.getInteger("https.proxyPort", 443));
        String env = System.getenv("HTTPS_PROXY") != null ? System.getenv("HTTPS_PROXY") : System.getenv("https_proxy");
        if (env == null || env.isBlank()) return null;
        try {
            URI u = URI.create(env.contains("://") ? env : "http://" + env);
            return u.getHost() == null ? null : new Proxy(Proxy.TYPE_HTTP, u.getHost(), u.getPort() < 0 ? 80 : u.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override public void close() {
        system.shutdown();
    }
}
