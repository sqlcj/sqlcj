package org.sqlcj.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.plugins.JavaPlugin;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.language.base.plugins.LifecycleBasePlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * Generates type-safe Java sources from a project's SQL during its build.
 *
 * <p>Applying this plugin applies Gradle's {@code java} plugin, registers the
 * {@code generateSqlcj} task, and adds the directory that task writes to the
 * main source set, so a project that holds a sqlcj configuration file needs no
 * further configuration to generate and compile. The {@code checkSqlcj},
 * {@code diffSqlcj}, and {@code verifySqlcj} tasks it also registers run only
 * when a build asks for them.
 */
public class SqlcjPlugin implements Plugin<Project> {

    public static final String EXTENSION_NAME = "sqlcj";

    public static final String COMPILER_CONFIGURATION_NAME = "sqlcjCompiler";

    public static final String GENERATE_TASK_NAME = "generateSqlcj";

    public static final String CHECK_TASK_NAME = "checkSqlcj";

    public static final String DIFF_TASK_NAME = "diffSqlcj";

    public static final String VERIFY_TASK_NAME = "verifySqlcj";

    private static final String GROUP_ID = "org.sqlcj";

    private static final String COMPILER_ARTIFACT_ID = "sqlcj-compiler";

    private static final String RUNTIME_ARTIFACT_ID = "sqlcj-runtime";

    private static final String VERSION_RESOURCE = "sqlcj-gradle-plugin.properties";

    private static final String VERSION_PROPERTY = "version";

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply(JavaPlugin.class);

        String pluginVersion = pluginVersion();

        SqlcjExtension extension = project.getExtensions()
            .create(EXTENSION_NAME, SqlcjExtension.class);

        // The command line tool runs in a JVM of its own, so it is resolved
        // through a configuration of its own and never reaches the project's
        // own classpath.
        Configuration compilerClasspath = project.getConfigurations()
            .create(COMPILER_CONFIGURATION_NAME, configuration -> {
                configuration.setDescription(
                    "The sqlcj command line tool that generates this project's Java sources."
                );
                configuration.defaultDependencies(
                    dependencies -> dependencies.add(
                        project.getDependencies().create(
                            "%s:%s:%s".formatted(GROUP_ID, COMPILER_ARTIFACT_ID, pluginVersion)
                        )
                    )
                );
            });

        Provider<SqlcjLayout> layout = project.getProviders().of(
            SqlcjLayoutSource.class,
            source -> source.parameters(parameters -> {
                parameters.getProjectDirectory().set(project.getLayout().getProjectDirectory());
                parameters.getConfigFile().set(extension.getConfigFile());
                parameters.getCompilerClasspath().from(compilerClasspath);
            })
        );

        TaskProvider<CheckSqlcj> check = project.getTasks()
            .register(CHECK_TASK_NAME, CheckSqlcj.class, task -> {
                task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
                task.setDescription("Checks this project's SQL without writing files.");
                configure(task, layout, compilerClasspath);
            });

        TaskProvider<DiffSqlcj> diff = project.getTasks()
            .register(DIFF_TASK_NAME, DiffSqlcj.class, task -> {
                task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
                task.setDescription("Fails if this project's generated Java sources are stale.");
                configure(task, layout, compilerClasspath);
            });

        project.getTasks()
            .register(VERIFY_TASK_NAME, VerifySqlcj.class, task -> {
                task.setGroup(LifecycleBasePlugin.VERIFICATION_GROUP);
                task.setDescription("Compares this project's SQL with a migrated PostgreSQL database.");
                configure(task, layout, compilerClasspath);
            });

        TaskProvider<GenerateSqlcj> generate = project.getTasks()
            .register(GENERATE_TASK_NAME, GenerateSqlcj.class, task -> {
                task.setGroup(LifecycleBasePlugin.BUILD_GROUP);
                task.setDescription("Generates Java sources from this project's SQL.");
                configure(task, layout, compilerClasspath);
                task.getPluginVersion().set(pluginVersion);
                task.getRuntimeVersion().set(runtimeVersion(project));
                task.getOutputDirectory()
                    .fileProvider(layout.map(value -> new File(value.outputDirectory())));
                // Both tasks read the output directory as it was before this
                // build, which generating would replace.
                task.mustRunAfter(check, diff);
            });

        // The generated directory is a source directory of the main source
        // set, named by the task that produces it, so every compilation
        // generates first and the Java compilation needs no configuration of
        // its own.
        project.getExtensions()
            .getByType(JavaPluginExtension.class)
            .getSourceSets()
            .named(SourceSet.MAIN_SOURCE_SET_NAME)
            .configure(sourceSet -> sourceSet.getJava().srcDir(generate));
    }

    /** Sets what every task that runs the command line tool needs. */
    private static void configure(
        SqlcjTask task,
        Provider<SqlcjLayout> layout,
        Configuration compilerClasspath
    ) {
        task.getConfigFile().fileProvider(layout.map(value -> new File(value.configFile())));
        task.getSqlSources().from(layout.map(SqlcjPlugin::sqlSources));
        task.getCompilerClasspath().from(compilerClasspath);
    }

    private static List<File> sqlSources(SqlcjLayout layout) {
        List<File> sources = new ArrayList<>(layout.sqlSources().size());

        for (String source : layout.sqlSources()) {
            sources.add(new File(source));
        }

        return sources;
    }

    /**
     * The version of the sqlcj runtime the project's compile classpath
     * resolves, read from the resolved dependency graph so that a runtime a
     * bill of materials or another dependency brings in is found too.
     */
    private static Provider<String> runtimeVersion(Project project) {
        return project.getConfigurations()
            .named(JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME)
            .flatMap(
                configuration -> configuration.getIncoming()
                    .getResolutionResult()
                    .getRootComponent()
                    .map(SqlcjPlugin::runtimeVersion)
            );
    }

    /**
     * The version of the sqlcj runtime reachable from {@code root}, or
     * {@code null} where the graph holds none.
     */
    private static String runtimeVersion(ResolvedComponentResult root) {
        Set<ComponentIdentifier> seen = new HashSet<>();
        Deque<ResolvedComponentResult> pending = new ArrayDeque<>();

        seen.add(root.getId());
        pending.add(root);

        while (!pending.isEmpty()) {
            for (DependencyResult dependency : pending.remove().getDependencies()) {
                if (!(dependency instanceof ResolvedDependencyResult resolved)) {
                    continue;
                }

                ResolvedComponentResult component = resolved.getSelected();

                if (!seen.add(component.getId())) {
                    continue;
                }

                ModuleVersionIdentifier module = component.getModuleVersion();

                if (
                    module != null
                        && GROUP_ID.equals(module.getGroup())
                        && RUNTIME_ARTIFACT_ID.equals(module.getName())
                ) {
                    return module.getVersion();
                }

                pending.add(component);
            }
        }

        return null;
    }

    /**
     * This plugin's own version, which its own build writes beside its
     * classes, so that the command line tool it defaults to and the runtime
     * version it requires are always the release the plugin belongs to.
     */
    private static String pluginVersion() {
        Properties properties = new Properties();

        try (InputStream resource = SqlcjPlugin.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (resource == null) {
                throw new GradleException(
                    "The org.sqlcj Gradle plugin carries no " + VERSION_RESOURCE
                );
            }

            properties.load(resource);
        } catch (IOException e) {
            throw new GradleException(
                "Cannot read the version of the org.sqlcj Gradle plugin",
                e
            );
        }

        String version = properties.getProperty(VERSION_PROPERTY);

        if (version == null || version.isBlank()) {
            throw new GradleException(
                "The org.sqlcj Gradle plugin states no version in " + VERSION_RESOURCE
            );
        }

        return version;
    }
}
