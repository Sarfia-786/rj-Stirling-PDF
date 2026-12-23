package stirling.software.SPDF.platform.documents;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** One tenant-owned configuration and a bounded set of original files produce a download. */
public interface DocumentTool {
    String route();

    String table();

    Result produce(Settings s, List<byte[]> files, String options) throws IOException;

    record Settings(Map<String, Object> values, String actor, String timestamp) {
        public String text(String name) {
            return java.util.Objects.requireNonNull(values.get(name), name).toString();
        }

        public long integer(String name) {
            return ((Number) values.get(name)).longValue();
        }

        public int number(String name) {
            return Math.toIntExact(integer(name));
        }

        public boolean flag(String name) {
            return (boolean) values.get(name);
        }
    }

    record Result(String filename, byte[] bytes) {
        public Result {
            PdfFiles.require(
                    bytes.length > 0 && bytes.length <= PdfFiles.MAX_OUTPUT,
                    "Output size exceeds limits.");
        }
    }
}
