package tools.jackson.core.unittest.sym;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JsonParser;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.sym.ByteQuadsCanonicalizer;
import tools.jackson.core.unittest.JacksonCoreTestBase;
import tools.jackson.core.unittest.async.AsyncTestBase;
import tools.jackson.core.unittest.testutil.AsyncReaderWrapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies that a document rejected for hash collisions in a symbol table
 * (or one that nearly filled the spill-over area) does not leave the shared
 * root symbol table in a corrupt state for later parsers.
 * [core#1835], [core#1936]
 */
class SymbolTableSpilloverMergeTest
    extends JacksonCoreTestBase
{
    private final static String[] PREFIXES = { "x0__________", "x1__________" };

    private final static int SEED = 33333;

    static class SymbolCountingJsonFactory extends JsonFactory
    {
        private static final long serialVersionUID = 1L;

        SymbolCountingJsonFactory() { }

        int byteSymbolSeed() { return _byteSymbolCanonicalizer.hashSeed(); }
        int byteSymbolCount() { return _byteSymbolCanonicalizer.size(); }

        // needed for non-blocking and DataInput parsers to be allowed for sub-class
        @Override
        public String getFormatName() { return FORMAT_NAME_JSON; }
    }

    // ByteQuadsCanonicalizer: byte-backed blocking parsers
    @Test
    void failedByteSymbolTableNotMerged() throws Exception
    {
        for (int mode : ALL_BINARY_MODES) {
            final SymbolCountingJsonFactory f = new SymbolCountingJsonFactory();
            for (String prefix : PREFIXES) {
                byte[] doc = _doc(_sameBucketNames(f.byteSymbolSeed(), prefix));
                assertThrows(StreamConstraintsException.class, () -> _parseAll(f, mode, doc));
            }
            _parseAll(f, mode, _validDoc());
        }
    }

    // ByteQuadsCanonicalizer: non-blocking parser
    @Test
    void failedByteSymbolTableNotMergedAsync() throws Exception
    {
        for (int bytesPerRead : new int[] { 1, 1000 }) {
            final SymbolCountingJsonFactory f = new SymbolCountingJsonFactory();
            for (String prefix : PREFIXES) {
                byte[] doc = _doc(_sameBucketNames(f.byteSymbolSeed(), prefix));
                assertThrows(StreamConstraintsException.class,
                        () -> _parseAllAsync(f, bytesPerRead, doc));
            }
            _parseAllAsync(f, bytesPerRead, _validDoc());
        }
    }

    // ByteQuadsCanonicalizer: same, but directly against the symbol table
    @Test
    void failedByteSymbolTableNotMergedDirect() throws Exception
    {
        final ByteQuadsCanonicalizer root = TestByteQuadsCanonicalizer.createRoot(SEED);

        final ByteQuadsCanonicalizer failing =
                root.makeChild(JsonFactory.Feature.collectDefaults());
        assertThrows(StreamConstraintsException.class, () -> {
            _addAll(failing, _sameBucketNames(SEED, PREFIXES[0]));
        });
        // Released failing table must not corrupt (or even reach) the root:
        failing.release();
        assertEquals(0, root.size());

        // ... and the root stays usable: a normal child still merges
        final ByteQuadsCanonicalizer ok =
                root.makeChild(JsonFactory.Feature.collectDefaults());
        _addAll(ok, Arrays.asList("a", "b", "c"));
        ok.release();
        assertEquals(3, root.size());
    }

    // ByteQuadsCanonicalizer: table with spill-over area mostly (but not completely)
    // full must not be merged either: later documents would fail when adding
    // more names that end up in spill-over
    @Test
    void mostlySpilledByteSymbolTableNotMerged() throws Exception
    {
        for (int mode : ALL_BINARY_MODES) {
            final SymbolCountingJsonFactory f = new SymbolCountingJsonFactory();
            final List<String> names = _sameBucketShortNames(f.byteSymbolSeed());

            _parseAll(f, mode, _doc(names.subList(0, 400)));
            assertEquals(0, f.byteSymbolCount());
            _parseAll(f, mode, _doc(names.subList(400, names.size())));
            _parseAll(f, mode, _validDoc());
        }
    }

    @Test
    void mostlySpilledByteSymbolTableNotMergedAsync() throws Exception
    {
        for (int bytesPerRead : new int[] { 1, 1000 }) {
            final SymbolCountingJsonFactory f = new SymbolCountingJsonFactory();
            final List<String> names = _sameBucketShortNames(f.byteSymbolSeed());

            _parseAllAsync(f, bytesPerRead, _doc(names.subList(0, 400)));
            assertEquals(0, f.byteSymbolCount());
            _parseAllAsync(f, bytesPerRead, _doc(names.subList(400, names.size())));
            _parseAllAsync(f, bytesPerRead, _validDoc());
        }
    }

    // ByteQuadsCanonicalizer: table with over half of spill-over area in use is
    // not merged; one with less is
    @Test
    void mostlySpilledByteSymbolTableNotMergedDirect() throws Exception
    {
        final List<String> names = _sameBucketShortNames(SEED);
        final ByteQuadsCanonicalizer root = TestByteQuadsCanonicalizer.createRoot(SEED);

        ByteQuadsCanonicalizer child = root.makeChild(JsonFactory.Feature.collectDefaults());
        int ix = 0;
        // spill-over area of 2048-slot table has room for 512 entries
        while (child.bucketCount() < 2048 || child.spilloverCount() <= 256) {
            String name = names.get(ix++);
            child.addName(name, calcQuads(name), 2);
        }
        child.release();
        assertEquals(0, root.size());

        child = root.makeChild(JsonFactory.Feature.collectDefaults());
        _addAll(child, names.subList(0, ix - 1));
        assertEquals(256, child.spilloverCount());
        child.release();
        assertEquals(ix - 1, root.size());
    }

    private void _addAll(ByteQuadsCanonicalizer symbols, List<String> names)
    {
        for (String name : names) {
            int[] q = calcQuads(name);
            symbols.addName(name, q, q.length);
        }
    }

    private void _parseAll(JsonFactory f, int mode, byte[] doc)
    {
        try (JsonParser p = createParser(f, mode, doc)) {
            while (p.nextToken() != null) { }
        }
    }

    private void _parseAllAsync(JsonFactory f, int bytesPerRead, byte[] doc)
    {
        AsyncReaderWrapper r = AsyncTestBase.asyncForBytes(f, bytesPerRead, doc, 0);
        try {
            while (r.nextToken() != null) { }
        } finally {
            r.close();
        }
    }

    // Names (of 4+ quads) that share low bits of hash for given seed, and so
    // end up in the same primary bucket, eventually filling the spill-over area
    private List<String> _sameBucketNames(int seed, String prefix)
    {
        return _sameBucketNames(seed, prefix, 0);
    }

    // Same, but with names of 8 bytes (2 full quads)
    private List<String> _sameBucketShortNames(int seed)
    {
        // start from first 7-character value
        return _sameBucketNames(seed, "k", 36 * 36 * 36 * 36 * 36 * 36);
    }

    private List<String> _sameBucketNames(int seed, String prefix, int start)
    {
        final ByteQuadsCanonicalizer hasher = TestByteQuadsCanonicalizer.createRoot(seed);
        final int mask = 0x7FF; // same bucket for tables of up to 2048 slots
        List<String> result = new ArrayList<>();
        for (int i = start; result.size() < 700; ++i) {
            String name = prefix + Integer.toString(i, 36);
            int[] q = calcQuads(name);
            int hash = (q.length == 2) ? hasher.calcHash(q[0], q[1])
                    : hasher.calcHash(q, q.length);
            if ((hash & mask) == 0) {
                result.add(name);
            }
        }
        return result;
    }

    private byte[] _validDoc()
    {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 3000; ++i) {
            names.add("field" + i);
        }
        return _doc(names);
    }

    static byte[] _doc(List<String> names)
    {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < names.size(); ++i) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(names.get(i)).append("\":0");
        }
        return utf8Bytes(sb.append('}').toString());
    }
}
