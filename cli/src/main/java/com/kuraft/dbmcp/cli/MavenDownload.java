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

/** Gets jars from a Maven repository. Does not use anything whose checksum is wrong or missing. */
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

    /** A session remembers failed downloads, so create a new one for each try to make retries work. */
    private CloseableSession session() {
        return new SessionBuilderSupplier(system).get()
                .withLocalRepositoryBaseDirectories(cache)
                .setSystemProperties(System.getProperties())
                .setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_FAIL)
                // Do not go to other sources that the jar's description names.
                .setIgnoreArtifactDescriptorRepositories(true)
                // When a description file (POM) is not available, do not silently leave out jars that are needed.
                .setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(false, false))
                .setDependencySelector(NEEDED)
                .setResolutionErrorPolicy(new SimpleResolutionErrorPolicy(false, false))
                .setConfigProperty("aether.connector.connectTimeout", 20_000)
                .setConfigProperty("aether.connector.requestTimeout", 60_000)
                .setUpdatePolicy(RepositoryPolicy.UPDATE_POLICY_ALWAYS)
                .build();
    }

    /** Follows only the jars needed to run. Does not look any further into optional parts (such as cloud authentication) and test dependencies. */
    private static final DependencySelector NEEDED = new DependencySelector() {
        @Override public boolean selectDependency(Dependency d) {
            return !d.isOptional() && !d.getScope().equals("test") && !d.getScope().equals("provided") && !d.getScope().equals("system");
        }
        @Override public DependencySelector deriveChildSelector(DependencyCollectionContext context) { return this; }
    };

    private interface Try<T> { T run() throws Exception; }

    /** When the source limits the number of requests, it returns 404 or 429 even for files that exist. Waits a while and retries a few times. */
    private static <T> T retry(String what, Try<T> work) throws IOException {
        Exception last = null;
        for (int i = 0; i < TRIES; i++) {
            try {
                if (i > 0) Thread.sleep(2000L * i);
                return work.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Stopped");
            } catch (Exception e) {
                last = e;
            }
        }
        throw new IOException(what + " failed: " + last.getMessage()
                + "\nIf the name and version are correct, the source may be limiting the number of requests. Wait a while and try again", last);
    }

    /** The driver's jar and the other jars it needs. The driver comes first. Does not download the jars yet. */
    Found find(String group, String artifact, String version) throws IOException {
        Artifact root = new DefaultArtifact(group, artifact, "jar", version);
        return retry("Getting the information", () -> { try (CloseableSession session = session()) {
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
        return retry("Downloading " + a.getArtifactId(), () -> { try (CloseableSession session = session()) {
            return system.resolveArtifact(session, new ArtifactRequest(a, List.of(repository), null)).getArtifact().getPath();
        } });
    }

    /** The size of the jar, or -1 if it is not known. */
    long size(Artifact a) {
        String url = repositoryUrl + a.getGroupId().replace('.', '/') + "/" + a.getArtifactId() + "/" + a.getVersion() + "/" + a.getArtifactId() + "-" + a.getVersion() + ".jar";
        if (!url.startsWith("http")) { // The source is file:///…, so HTTP cannot be used
            try {
                return Files.size(Path.of(URI.create(url)));
            } catch (IOException | RuntimeException e) {
                return -1;
            }
        }
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL);
        if (proxy != null) b.proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(proxy.getHost(), proxy.getPort())));
        try (HttpClient client = b.build()) {
            return retry("Checking the size", () -> {
                HttpResponse<Void> r = client.send(HttpRequest.newBuilder(URI.create(url)).method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode());
                return r.headers().firstValueAsLong("content-length").orElse(-1);
            });
        } catch (IOException | IllegalArgumentException e) {
            return -1;
        }
    }

    /** The proxy from the Java settings, or else from the environment variable HTTPS_PROXY. */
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
