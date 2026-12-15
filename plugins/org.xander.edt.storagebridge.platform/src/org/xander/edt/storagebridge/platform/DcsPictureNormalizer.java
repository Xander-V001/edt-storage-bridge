package org.xander.edt.storagebridge.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Rewrites DCS picture values written by the 1C 8.5 XML dump in the
 * "readable" form into the form the EDT importer understands.
 *
 * Platform 8.5 writes a picture parameter of DCS appearance as
 * {@code <dcscor:value xmlns:d8p1="http://v8.1c.ru/8.3/xcf/readable"
 * xsi:type="d8p1:Picture"><d8p1:Ref>StdPicture.X</d8p1:Ref>
 * <d8p1:LoadTransparent>true</d8p1:LoadTransparent></dcscor:value>}.
 * The EDT 2026.2 model reads that as an empty value (xsi:nil) and a
 * comparison/merge then writes the empty value into the project. The same
 * picture written as {@code xsi:type="v8ui:Picture" ref="v8ui:X"} is read
 * correctly (verified 15.12.2026 by importing both forms of one report into
 * EDT; this is also the form EDT itself stores).
 *
 * Only that exact shape is rewritten: a reference to StdPicture/CommonPicture
 * with LoadTransparent=true or absent. Any other content (inline picture,
 * LoadTransparent=false, other references) is left untouched.
 */
public final class DcsPictureNormalizer {

    static final String READABLE_NS = "http://v8.1c.ru/8.3/xcf/readable";
    static final String UI_NS = "http://v8.1c.ru/8.1/data/ui";

    private static final byte[] MARKER =
        (READABLE_NS + "\" xsi:type=\"").getBytes(StandardCharsets.US_ASCII);

    private static final Pattern VALUE = Pattern.compile(
        "<(?<el>[\\w.:-]*value) xmlns:(?<p>[\\w.-]+)=\""
        + Pattern.quote(READABLE_NS) + "\" xsi:type=\"\\k<p>:Picture\">\\s*"
        + "<\\k<p>:Ref>(?:StdPicture|CommonPicture)\\.(?<n>[^<.\\s]+)</\\k<p>:Ref>\\s*"
        + "(?:<\\k<p>:LoadTransparent>true</\\k<p>:LoadTransparent>\\s*)?"
        + "</\\k<el>>");

    private static final Pattern ROOT_UI = Pattern.compile(
        "^(?:\\uFEFF)?(?:<\\?[^>]*\\?>\\s*)?(?:<!--.*?-->\\s*)*<[^>]*xmlns:v8ui=\""
        + Pattern.quote(UI_NS) + "\"", Pattern.DOTALL);

    private DcsPictureNormalizer() {
    }

    /** Result of a stage pass. */
    public record Result(int files, int values) {
    }

    /** Normalize every *.xml file of the staged native XML in place. */
    public static Result normalize(Path nativeXml) throws IOException {
        if (!Files.isDirectory(nativeXml, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(nativeXml)) {
            throw new IOException("Native XML directory missing");
        }
        int files = 0;
        int values = 0;
        List<Path> candidates;
        try (Stream<Path> all = Files.walk(nativeXml)) {
            candidates = all
                .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> p.getFileName().toString().endsWith(".xml"))
                .toList();
        }
        for (Path file : candidates) {
            byte[] bytes = Files.readAllBytes(file);
            if (indexOf(bytes, MARKER) < 0) {
                continue;
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            Rewrite rewrite = rewrite(text);
            if (rewrite.values() == 0) {
                continue;
            }
            Path temp = file.resolveSibling(file.getFileName() + ".sbtmp");
            Files.write(temp, rewrite.text().getBytes(StandardCharsets.UTF_8));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            files++;
            values += rewrite.values();
        }
        return new Result(files, values);
    }

    /** Text rewrite; package-visible for tests. */
    record Rewrite(String text, int values) {
    }

    static Rewrite rewrite(String text) {
        Matcher m = VALUE.matcher(text);
        if (!m.find()) {
            return new Rewrite(text, 0);
        }
        String declaration = ROOT_UI.matcher(text).find()
            ? "" : " xmlns:v8ui=\"" + UI_NS + "\"";
        StringBuilder out = new StringBuilder(text.length());
        int count = 0;
        do {
            String replacement = "<" + m.group("el") + declaration
                + " xsi:type=\"v8ui:Picture\" ref=\"v8ui:" + m.group("n") + "\"/>";
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
            count++;
        } while (m.find());
        m.appendTail(out);
        return new Rewrite(out.toString(), count);
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        outer:
        for (int i = 0; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
