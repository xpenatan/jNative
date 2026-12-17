import com.github.xpenatan.jnative.interop.NativeImport;
import com.github.xpenatan.jnative.interop.NativeInclude;

@NativeInclude("jnative_imports.h")
public class DiagnosticsCost {
    @NativeImport("measure_cost")
    static int measure(int iterations) { return 0; }

    public static void main(String[] args) {
        int iterations = args.length > 0 && args[0].equals("bench") ? 50_000_000 : 0;
        System.out.println(measure(iterations));
    }
}
