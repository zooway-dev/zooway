import com.sun.source.util.JavacTask;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.util.ElementFilter;
import javax.tools.ToolProvider;

/** Read the compiled JUnit methods without loading test classes or starting their fixtures. */
public class CompiledTests {
    public static void main(String[] args) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        for (String module : args) {
            Path root = Path.of(module, "target", "test-classes");
            // Only read symbols. Annotations on unrelated methods can reference enums outside this directory.
            var options = List.of("-proc:none", "-nowarn", "-classpath", root.toString());
            var model = ((JavacTask) compiler.getTask(null, null, null, options, null, List.of())).getElements();
            try (var files = Files.walk(root)) {
                for (Path path : files.filter(CompiledTests::topLevel).sorted().toList()) {
                    String file = root.relativize(path).toString();
                    String name = file.substring(0, file.length() - 6).replace(java.io.File.separatorChar, '.');
                    var type = model.getTypeElement(name);
                    for (var method : ElementFilter.methodsIn(type.getEnclosedElements())) {
                        record(module, name, method);
                    }
                }
            }
        }
    }

    private static boolean topLevel(Path path) {
        String file = path.getFileName().toString();
        return file.endsWith(".class") && !file.contains("$");
    }

    private static void record(String module, String name, ExecutableElement method) {
        boolean parameterized = false;
        int values = 0;
        String key = module + "\t" + name + "\t" + method.getSimpleName();
        // Surefire appends simple parameter types only for methods with arguments.
        if (!method.getParameters().isEmpty()) {
            key += method.getParameters().stream().map(p -> p.asType().toString())
                .map(t -> t.substring(t.lastIndexOf('.') + 1)).collect(Collectors.joining(", ", "(", ")"));
        }
        for (var annotation : method.getAnnotationMirrors()) {
            switch (annotation.getAnnotationType().toString()) {
                case "org.junit.jupiter.api.Test" -> System.out.println(key);
                case "org.junit.jupiter.params.ParameterizedTest" -> parameterized = true;
                case "org.junit.jupiter.params.provider.ValueSource" ->
                    values = ((List<?>) annotation.getElementValues().values().iterator().next().getValue()).size();
            }
        }
        if (parameterized) {
            if (values == 0) throw new IllegalArgumentException("Missing CI invocation count for " + key);
            for (int index = 1; index <= values; index++) System.out.println(key + "[" + index + "]");
        }
    }
}
