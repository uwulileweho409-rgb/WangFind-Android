package com.wangfind.journey.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Test data are fixed functions of a per-run nonce. The launcher cannot supply file names or URIs. */
final class AttachmentPolicy {
    static final String TEXT = "text/plain";
    static final String PDF = "application/pdf";
    private static final String DOCUMENT = "content://com\\.wangfind\\.android\\.documents/document/" +
        "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

    static void require(boolean ok) {
        if (!ok) throw new IllegalStateException();
    }

    static void session(String nonce, long age) {
        require(nonce != null && nonce.matches("[a-f0-9]{8}") && age >= 0 && age < 180_000);
    }

    static void document(String uri) {
        require(uri != null && uri.matches(DOCUMENT));
    }

    static void types(boolean pair, String primary, String[] clip) {
        require((pair ? "*/*" : TEXT).equals(primary));
        if (clip == null) {
            require(!pair); // A single GET_CONTENT result may carry just data and type.
            return;
        }
        Set<String> types = new HashSet<>(Arrays.asList(clip));
        require(clip.length == (pair ? 2 : 1) && types.size() == clip.length &&
            types.contains(TEXT) && (!pair || types.contains(PDF)));
    }

    static byte[] sample(String nonce, String name, String type, long size, int flags) {
        session(nonce, 0);
        boolean pdf = PDF.equals(type);
        require((pdf || TEXT.equals(type)) && flags == 0);
        require(("wf15-" + nonce + (pdf ? ".pdf" : ".txt")).equals(name));
        byte[] expected = (pdf ? "%PDF-1.4\n%WF15 " + nonce + "\n%%EOF\n" :
            "WF15 " + nonce + " text\n").getBytes(StandardCharsets.US_ASCII);
        require(size == expected.length);
        return expected;
    }

    static void bytes(InputStream stream, byte[] expected) throws IOException {
        require(stream != null);
        for (byte value : expected) require(stream.read() == (value & 0xff));
        require(stream.read() == -1);
    }
}
