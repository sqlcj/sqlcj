package org.sqlcj.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Reads a project's generation layout from its sqlcj configuration file, with
 * the command line tool's own locator and loader.
 *
 * <p>The tool is loaded from the {@code sqlcjCompiler} classpath into a class
 * loader of its own, whose parent is the platform class loader and which is
 * closed again after the file has been read. The configuration file is
 * therefore found by the command line tool's rule and reported with its
 * diagnostic, no Gradle setting repeats what the file already states, and no
 * compiler class or compiler dependency reaches Gradle's own classpath.
 *
 * <p>Reading happens in a {@link ValueSource} so that Gradle tracks the file as
 * a configuration input and can reuse a configuration cache entry while it is
 * unchanged.
 */
public abstract class SqlcjLayoutSource
    implements ValueSource<SqlcjLayout, SqlcjLayoutSource.Parameters> {

    /**
     * How a user of this plugin names a configuration file explicitly, which
     * completes the advice of the conflict diagnostic.
     */
    private static final String CONFIG_FILE_OVERRIDE = "set sqlcj.configFile";

    private static final String LOCATOR_CLASS = "org.sqlcj.config.ConfigFileLocator";

    private static final String LOADER_CLASS = "org.sqlcj.config.YamlConfigLoader";

    private static final String CONFIGURATION_EXCEPTION_CLASS = "org.sqlcj.config.ConfigurationException";

    public interface Parameters extends ValueSourceParameters {

        DirectoryProperty getProjectDirectory();

        RegularFileProperty getConfigFile();

        ConfigurableFileCollection getCompilerClasspath();
    }

    @Override
    public SqlcjLayout obtain() {
        Path projectDirectory = getParameters()
            .getProjectDirectory()
            .get()
            .getAsFile()
            .toPath()
            .toAbsolutePath()
            .normalize();

        RegularFile configFile = getParameters().getConfigFile().getOrNull();

        Set<File> classpath = getParameters().getCompilerClasspath().getFiles();

        ClassLoader previous = Thread.currentThread().getContextClassLoader();

        try (
            URLClassLoader loader = new URLClassLoader(
                urls(classpath),
                ClassLoader.getPlatformClassLoader()
            )
        ) {
            // The command line tool's configuration loader reads its YAML
            // factory through the context class loader, which inside Gradle is
            // not the loader the tool was just loaded from.
            Thread.currentThread().setContextClassLoader(loader);

            return read(
                loader,
                projectDirectory,
                configFile == null ? null : configFile.getAsFile()
            );
        } catch (IOException e) {
            throw new GradleException("Cannot close the sqlcj compiler class loader", e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    private URL[] urls(Set<File> classpath) {
        List<URL> urls = new ArrayList<>(classpath.size());

        for (File entry : classpath) {
            try {
                urls.add(entry.toURI().toURL());
            } catch (MalformedURLException e) {
                throw new GradleException(
                    "Cannot read the sqlcjCompiler classpath entry " + entry,
                    e
                );
            }
        }

        return urls.toArray(new URL[0]);
    }

    private SqlcjLayout read(ClassLoader loader, Path projectDirectory, File configFile) {
        try {
            Path file = configFile == null
                ? locate(loader, projectDirectory)
                : configFile.toPath().toAbsolutePath().normalize();

            return layout(file, load(loader, file));
        } catch (InvocationTargetException e) {
            throw failure(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new GradleException(
                "Cannot read a sqlcj configuration file with the sqlcjCompiler classpath; "
                    + "it does not hold the sqlcj command line tool",
                e
            );
        }
    }

    private Path locate(ClassLoader loader, Path projectDirectory)
        throws ReflectiveOperationException {
        return (Path) loader.loadClass(LOCATOR_CLASS)
            .getMethod("locate", Path.class, String.class)
            .invoke(null, projectDirectory, CONFIG_FILE_OVERRIDE);
    }

    private Object load(ClassLoader loader, Path configFile) throws ReflectiveOperationException {
        Class<?> loaderClass = loader.loadClass(LOADER_CLASS);

        return loaderClass.getMethod("load", Path.class)
            .invoke(loaderClass.getConstructor().newInstance(), configFile);
    }

    /**
     * The inputs and the output the loaded configuration states, read from the
     * loaded value's own accessors so that the configuration format stays the
     * command line tool's.
     */
    private SqlcjLayout layout(Path configFile, Object config) throws ReflectiveOperationException {
        List<String> sqlSources = new ArrayList<>();

        for (Object group : (List<?>) read(config, "sql")) {
            for (Object schema : (List<?>) read(group, "schema")) {
                sqlSources.add((String) schema);
            }

            sqlSources.add((String) read(group, "queries"));
        }

        return new SqlcjLayout(
            configFile.toString(),
            sqlSources,
            (String) read(read(config, "java"), "out")
        );
    }

    private Object read(Object value, String property) throws ReflectiveOperationException {
        return value.getClass().getMethod(property).invoke(value);
    }

    /**
     * Reports a configuration the command line tool refuses as it prints it,
     * with no stack trace, so that a mistake in the project's own
     * configuration file reads the same from Gradle as from the command line.
     */
    private GradleException failure(Throwable cause) {
        if (
            cause != null
                && CONFIGURATION_EXCEPTION_CLASS.equals(cause.getClass().getName())
        ) {
            return new GradleException("sqlcj: " + cause.getMessage());
        }

        return new GradleException("Cannot read the sqlcj configuration", cause);
    }
}
