import java.nio.file.*;
public class Dump { public static void main(String[] a) throws Exception {
  Files.writeString(Path.of(a[0]), com.traceability.inventory.MainReconcileRules.EVALUATE_SQL);
}}
