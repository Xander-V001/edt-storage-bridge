package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Test;
import org.xander.edt.storagebridge.platform.DcsPictureNormalizer;

public class DcsPictureNormalizerTest {

    private static final String HEAD = "﻿<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
        + "<DataCompositionSchema xmlns=\"http://v8.1c.ru/8.1/data-composition-system/schema\""
        + " xmlns:v8ui=\"http://v8.1c.ru/8.1/data/ui\""
        + " xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\r\n";

    private static String readable(String prefix, String ref, String transparent) {
        return "<dcscor:value xmlns:" + prefix + "=\"http://v8.1c.ru/8.3/xcf/readable\" xsi:type=\""
            + prefix + ":Picture\">\r\n\t<" + prefix + ":Ref>" + ref + "</" + prefix + ":Ref>\r\n"
            + (transparent == null ? "" : "\t<" + prefix + ":LoadTransparent>" + transparent
                + "</" + prefix + ":LoadTransparent>\r\n")
            + "</dcscor:value>";
    }

    @Test
    public void stdAndCommonPicturesBecomeEdtForm() throws Exception {
        Path root = Files.createTempDirectory("sb-dcs-pic");
        Path file = Files.createDirectories(root.resolve("Reports/R/Templates/T/Ext"))
            .resolve("Template.xml");
        String text = HEAD
            + readable("d8p1", "StdPicture.AppearanceCheckBox", "true") + "\r\n"
            + readable("d10p1", "CommonPicture.Папка", null) + "\r\n"
            + "</DataCompositionSchema>";
        Files.writeString(file, text, StandardCharsets.UTF_8);

        var result = DcsPictureNormalizer.normalize(root);

        assertEquals(1, result.files());
        assertEquals(2, result.values());
        String after = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(after.startsWith("﻿<?xml"));
        assertTrue(after.contains(
            "<dcscor:value xsi:type=\"v8ui:Picture\" ref=\"v8ui:AppearanceCheckBox\"/>"));
        assertTrue(after.contains(
            "<dcscor:value xsi:type=\"v8ui:Picture\" ref=\"v8ui:Папка\"/>"));
        assertFalse(after.contains("xcf/readable"));
    }

    @Test
    public void otherShapesStayUntouched() throws Exception {
        Path root = Files.createTempDirectory("sb-dcs-pic");
        Path file = root.resolve("Template.xml");
        String text = HEAD
            + readable("d8p1", "StdPicture.AppearanceCross", "false") + "\r\n"
            + readable("d8p1", "Catalog.X.Picture", "true") + "\r\n"
            + "<Picture>\r\n\t<xr:Ref>StdPicture.Print</xr:Ref>\r\n</Picture>\r\n"
            + "</DataCompositionSchema>";
        Files.writeString(file, text, StandardCharsets.UTF_8);

        var result = DcsPictureNormalizer.normalize(root);

        assertEquals(0, result.values());
        assertEquals(text, Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    public void declaresUiNamespaceWhenRootLacksIt() throws Exception {
        Path root = Files.createTempDirectory("sb-dcs-pic");
        Path file = root.resolve("Settings.xml");
        Files.writeString(file, "<Settings xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
            + readable("d4p1", "StdPicture.Print", "true") + "</Settings>",
            StandardCharsets.UTF_8);

        DcsPictureNormalizer.normalize(root);

        assertTrue(Files.readString(file, StandardCharsets.UTF_8).contains(
            "<dcscor:value xmlns:v8ui=\"http://v8.1c.ru/8.1/data/ui\" xsi:type=\"v8ui:Picture\""
            + " ref=\"v8ui:Print\"/>"));
    }
}
