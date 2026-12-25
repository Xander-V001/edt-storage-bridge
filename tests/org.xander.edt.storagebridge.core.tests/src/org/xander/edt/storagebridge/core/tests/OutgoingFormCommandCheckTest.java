package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.xander.edt.storagebridge.core.OutgoingFormCommandCheck;
import org.xander.edt.storagebridge.core.OutgoingFormCommandCheck.EmptyFormCommandsException;
import org.xander.edt.storagebridge.core.OutgoingFormCommandCheck.Violation;

/**
 * Real files: the native EDT export of publish 21.12 (repository revision
 * 34486, stale EDT derived data), the standard EDT export after Clean project
 * and the project Form.form sources of Зарплата 5.5.
 */
public class OutgoingFormCommandCheckTest {
    private static final String IS = "Documents/ИзменениеСтавок";
    private static final String NPS = "Documents/НачислениеПоСреднему";
    private static final String RN = "Documents/РегистрацияНевыходов";
    private static final String LIST = "ФормаСписка";

    private Path root;
    private Path export;
    private Path src;

    @Before
    public void setUp() throws IOException {
        root = Files.createTempDirectory("form-commands");
        export = root.resolve("export");
        src = root.resolve("src");
    }

    @After
    public void tearDown() throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Test
    public void staleExportOfIzmenenieStavokIsStopped() throws IOException {
        String file = form(IS, LIST, "publish-izmenenie-list.xml", "src-izmenenie-list.form");

        List<Violation> found = OutgoingFormCommandCheck.find(export, src,
            Map.of(IS, "Document.ИзменениеСтавок"), List.of(file));

        assertEquals(4, found.size());
        var elements = new ArrayList<String>();
        for (Violation v : found) {
            assertEquals("Document.ИзменениеСтавок.ФормаСписка", v.form());
            elements.add(v.element());
        }
        assertEquals(List.of("ФормаПровести", "ФормаОтменаПроведения",
            "ФормаУстановитьПометкуУдаления", "ФормаУстановитьИнтервал"), elements);
        assertEquals("Form.StandardCommand.Post", found.get(0).projectCommand());

        try {
            OutgoingFormCommandCheck.require(export, src,
                Map.of(IS, "Document.ИзменениеСтавок"), List.of(file));
            fail("Publication must stop before Designer");
        } catch (EmptyFormCommandsException ex) {
            assertEquals(4, ex.violations().size());
            assertTrue(ex.getMessage(), ex.getMessage().startsWith(
                "EDT выгрузил пустые команды у кнопок форм: "
                + "Document.ИзменениеСтавок.ФормаСписка: ФормаПровести, "
                + "ФормаОтменаПроведения, ФормаУстановитьПометкуУдаления, "
                + "ФормаУстановитьИнтервал"));
            assertTrue(ex.getMessage(), ex.getMessage().endsWith(
                ". Выполните Clean проекта в EDT и повторите помещение."));
        }
    }

    @Test
    public void correctFormOfTheSamePublishPasses() throws IOException {
        String file = form(NPS, LIST, "publish-nachislenie-list.xml", "src-nachislenie-list.form");

        OutgoingFormCommandCheck.require(export, src,
            Map.of(NPS, "Document.НачислениеПоСреднему"), List.of(file));
    }

    @Test
    public void zeroAlsoInProjectSourceIsNotAViolation() throws IOException {
        String file = form(RN, LIST, "clean-registracia-list.xml", "src-registracia-list.form");

        assertEquals(List.of(), OutgoingFormCommandCheck.find(export, src,
            Map.of(RN, "Document.РегистрацияНевыходов"), List.of(file)));
    }

    @Test
    public void exportAfterCleanProjectPasses() throws IOException {
        String file = form(IS, LIST, "clean-izmenenie-list.xml", "src-izmenenie-list.form");

        assertEquals(List.of(), OutgoingFormCommandCheck.find(export, src,
            Map.of(IS, "Document.ИзменениеСтавок"), List.of(file)));
    }

    @Test
    public void missingProjectElementOrFormIsNotAViolation() throws IOException {
        String file = IS + "/Forms/" + LIST + "/Ext/Form.xml";
        copy("publish-izmenenie-list.xml", export.resolve(file));
        Files.createDirectories(src.resolve(IS).resolve("Forms").resolve(LIST));
        // No Form.form in the project: nothing to compare with.
        assertEquals(List.of(), OutgoingFormCommandCheck.find(export, src,
            Map.of(IS, "Document.ИзменениеСтавок"), List.of(file)));

        Files.writeString(src.resolve(IS + "/Forms/" + LIST + "/Form.form"),
            "<form:Form xmlns:form=\"http://g5.1c.ru/v8/dt/form\">"
            + "<items><name>ДругаяКнопка</name><commandName>Form.Command.X</commandName></items>"
            + "</form:Form>", StandardCharsets.UTF_8);
        assertEquals(List.of(), OutgoingFormCommandCheck.find(export, src,
            Map.of(IS, "Document.ИзменениеСтавок"), List.of(file)));
    }

    @Test
    public void commonFormLayoutAndOutOfScopeFiles() throws IOException {
        String owner = "CommonForms/ОбщаяФорма";
        String file = owner + "/Ext/Form.xml";
        copy("publish-izmenenie-list.xml", export.resolve(file));
        copy("src-izmenenie-list.form", src.resolve(owner + "/Form.form"));
        String foreign = form(IS, LIST, "publish-izmenenie-list.xml", "src-izmenenie-list.form");

        List<Violation> found = OutgoingFormCommandCheck.find(export, src,
            Map.of(owner, "CommonForm.ОбщаяФорма"),
            List.of(file, foreign, owner + ".xml", "ConfigDumpInfo.xml"));

        assertEquals(4, found.size());
        assertEquals("CommonForm.ОбщаяФорма", found.get(0).form());
    }

    @Test
    public void messageIsBounded() {
        var many = new ArrayList<Violation>();
        for (int f = 0; f < 12; f++) {
            for (int i = 0; i < 10; i++) {
                many.add(new Violation("Document.Д" + f + ".Форма", "Кнопка" + i, "Form.Command.К"));
            }
        }
        String text = OutgoingFormCommandCheck.message(many);
        assertTrue(text, text.contains("Document.Д0.Форма: Кнопка0, "));
        assertTrue(text, text.contains("Кнопка7 и ещё 2"));
        assertTrue(text, !text.contains("Document.Д10.Форма"));
        assertTrue(text, text.contains("; и ещё форм: 2 (всего элементов: 120, форм: 12)"));
    }

    private String form(String owner, String name, String exported, String source)
            throws IOException {
        String file = owner + "/Forms/" + name + "/Ext/Form.xml";
        copy(exported, export.resolve(file));
        copy(source, src.resolve(owner + "/Forms/" + name + "/Form.form"));
        return file;
    }

    private static void copy(String resource, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (InputStream in = OutgoingFormCommandCheckTest.class
                .getResourceAsStream("formcommands/" + resource)) {
            if (in == null) throw new IOException("Missing fixture " + resource);
            Files.copy(in, target);
        }
    }
}
