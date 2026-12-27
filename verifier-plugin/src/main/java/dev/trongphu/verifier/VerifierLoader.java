package dev.trongphu.verifier;

import io.papermc.paper.plugin.loader.PluginClasspathBuilder;
import io.papermc.paper.plugin.loader.PluginLoader;
import io.papermc.paper.plugin.loader.library.impl.MavenLibraryResolver;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;

/** Downloads OW2 ASM at load time. Gson, SnakeYAML and the SQLite driver come with Paper. */
@SuppressWarnings("UnstableApiUsage")
public final class VerifierLoader implements PluginLoader {
    private static final String MAVEN_CENTRAL_URL = "https://repo.maven.apache.org/maven2/";

    @Override
    public void classloader(PluginClasspathBuilder builder) {
        MavenLibraryResolver resolver = new MavenLibraryResolver();
        resolver.addDependency(new Dependency(new DefaultArtifact("org.ow2.asm:asm:9.8"), null));
        resolver.addRepository(new RemoteRepository.Builder("central", "default", MAVEN_CENTRAL_URL).build());
        builder.addLibrary(resolver);
    }
}
