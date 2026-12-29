package com.wangfind.journey.attachment;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** A host self-test of the receipt checks, not a substitute for cross-UID device verification. */
public final class AttachmentPolicyTest {
    private static final String NONCE = "f71552a9";
    private static final String URI =
        "content://com.wangfind.android.documents/document/00000000-0000-4000-8000-000000000000";
    private static final String TEXT = "text/plain";
    private static final String PDF = "application/pdf";
    private static int rejected;

    private interface Case {
        void run() throws Exception;
    }

    private static void refuse(Case invalid) throws Exception {
        try {
            invalid.run();
        } catch (IllegalStateException expected) {
            rejected++;
            return;
        }
        throw new AssertionError("Invalid attachment accepted");
    }

    private static void checkSample(String name, String type, String data) throws Exception {
        byte[] expected = data.getBytes(StandardCharsets.US_ASCII);
        int size = expected.length;
        byte[] checked = AttachmentPolicy.sample(NONCE, name, type, size, 0);
        AttachmentPolicy.bytes(new ByteArrayInputStream(expected), checked);
        refuse(() -> AttachmentPolicy.sample("00000000", name, type, size, 0));
        refuse(() -> AttachmentPolicy.sample(NONCE, name, type, size + 1, 0));
        refuse(() -> AttachmentPolicy.sample(NONCE, name, type, size, 1));
        refuse(() -> AttachmentPolicy.sample(NONCE, name, type.equals(TEXT) ? PDF : TEXT, size, 0));
        refuse(() -> AttachmentPolicy.sample(NONCE, name, "image/jpeg", size, 0));
        refuse(() -> AttachmentPolicy.bytes(new ByteArrayInputStream(Arrays.copyOf(expected, size + 1)), checked));
        refuse(() -> AttachmentPolicy.bytes(new ByteArrayInputStream(Arrays.copyOf(expected, size - 1)), checked));
        expected[0] ^= 1;
        refuse(() -> AttachmentPolicy.bytes(new ByteArrayInputStream(expected), checked));
    }

    public static void main(String[] args) throws Exception {
        AttachmentPolicy.session(NONCE, 179_999);
        refuse(() -> AttachmentPolicy.session(null, 0));
        refuse(() -> AttachmentPolicy.session("../nonce", 0));
        refuse(() -> AttachmentPolicy.session(NONCE, -1));
        refuse(() -> AttachmentPolicy.session(NONCE, 180_000));
        AttachmentPolicy.document(URI);
        for (String invalid : Arrays.asList(null, URI + "?a", URI + "#a", URI + "/extra",
            URI.replace("content", "file"), URI.replace("documents", "foreign"),
            URI.replace("4000", "3000"), URI.replace("/document/", "/tree/"))) {
            refuse(() -> AttachmentPolicy.document(invalid));
        }
        AttachmentPolicy.types(false, TEXT, null);
        AttachmentPolicy.types(false, TEXT, new String[]{TEXT});
        AttachmentPolicy.types(true, "*/*", new String[]{TEXT, PDF});
        AttachmentPolicy.types(true, "*/*", new String[]{PDF, TEXT});
        refuse(() -> AttachmentPolicy.types(false, TEXT, new String[]{PDF}));
        refuse(() -> AttachmentPolicy.types(false, "*/*", new String[]{TEXT}));
        refuse(() -> AttachmentPolicy.types(true, "*/*", null));
        refuse(() -> AttachmentPolicy.types(true, "*/*", new String[]{"*/*"}));
        refuse(() -> AttachmentPolicy.types(true, "*/*", new String[]{TEXT, TEXT}));
        refuse(() -> AttachmentPolicy.types(true, "*/*", new String[]{TEXT, PDF, TEXT}));
        refuse(() -> AttachmentPolicy.types(true, TEXT, new String[]{TEXT, PDF}));
        checkSample("wf15-f71552a9.txt", TEXT, "WF15 f71552a9 text\n");
        checkSample("wf15-f71552a9.pdf", PDF, "%PDF-1.4\n%WF15 f71552a9\n%%EOF\n");
        System.out.println("WF15_CLIENT_POLICY_OK files=2 negative=" + rejected);
    }
}
