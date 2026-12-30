package today.honkai.oronix;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.TimeZone;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Runs top-level *Test mains matching any supplied class name or substring. */
public final class PureJvmTestRunner {
    private PureJvmTestRunner() {}

    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        URL classes = PureJvmTestRunner.class.getProtectionDomain().getCodeSource().getLocation();
        List<String> suites = discover(Path.of(classes.toURI()), args);
        if (suites.isEmpty()) {
            System.err.println("No test suites found in " + classes + " for " + Arrays.toString(args));
            System.exit(1);
        }

        int executed = 0;
        boolean failed = false;
        for (String suite : suites) {
            executed++;
            try {
                runSuite(classes, suite);
            } catch (Throwable failure) {
                System.err.println("FAILED " + suite);
                failure.printStackTrace();
                failed = true;
                break;
            }
        }
        System.out.printf(Locale.ROOT, "Pure JVM %s (%d %s executed in %.3f s)%n",
                failed ? "FAILED" : "PASSED", executed, executed == 1 ? "suite" : "suites",
                (System.nanoTime() - start) / 1e9);
        if (failed) System.exit(1);
    }

    private static List<String> discover(Path root, String[] filters) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile)
                    .map(root::relativize)
                    .map(Path::toString)
                    .filter(path -> path.endsWith("Test.class") && !path.contains("$"))
                    .map(path -> path.substring(0, path.length() - ".class".length())
                            .replace(File.separatorChar, '.'))
                    .filter(name -> filters.length == 0 || Arrays.stream(filters).anyMatch(name::contains))
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static void runSuite(URL classes, String suite) throws Throwable {
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        Properties properties = System.getProperties();
        Locale locale = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        TimeZone zone = TimeZone.getDefault();
        PrintStream stdout = System.out;
        PrintStream stderr = System.err;
        try (SuiteClassLoader loader = new SuiteClassLoader(classes)) {
            thread.setContextClassLoader(loader);
            System.setProperties((Properties) properties.clone());
            Method main = loader.loadClass(suite).getMethod("main", String[].class);
            if (!Modifier.isStatic(main.getModifiers()) || main.getReturnType() != void.class) {
                throw new NoSuchMethodException(suite + " requires public static void main(String[])");
            }
            main.invoke(null, (Object) new String[0]);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        } finally {
            thread.setContextClassLoader(context);
            System.setProperties(properties);
            Locale.setDefault(locale);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
            TimeZone.setDefault(zone);
            System.setOut(stdout);
            System.setErr(stderr);
        }
    }

    /** Load project classes child-first so each suite gets fresh application statics. */
    private static final class SuiteClassLoader extends URLClassLoader {
        SuiteClassLoader(URL classes) {
            super(new URL[] {classes}, ClassLoader.getPlatformClassLoader());
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("today.honkai.oronix.")) return super.loadClass(name, resolve);
            Class<?> type = findLoadedClass(name);
            if (type == null) type = findClass(name);
            if (resolve) resolveClass(type);
            return type;
        }
    }
}
