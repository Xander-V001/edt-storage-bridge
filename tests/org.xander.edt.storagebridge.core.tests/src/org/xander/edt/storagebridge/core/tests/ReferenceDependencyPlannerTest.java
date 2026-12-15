package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.Test;
import org.xander.edt.storagebridge.platform.ReferenceDependencyPlanner;

/**
 * Cases observed on a real 1C:EDT selective receive (December 2026): the
 * isolated EDT import lost references to objects outside the native patch.
 */
public final class ReferenceDependencyPlannerTest {

    private static final Set<String> INVENTORY = Set.of(
        "CommonCommand.Синхронизировать",
        "ExchangePlan.Полный", "ExchangePlan.ПоОрганизации",
        "DataProcessor.ДокументооборотСКонтролирующимиОрганами",
        "Catalog.Сотрудники", "Catalog.Организации",
        "Report.АнализПравДоступа",
        "CommonPicture.УровеньДоступаПросмотр",
        "CommonPicture.УровеньДоступаПросмотр.Picture",
        "StyleItem.ЦветТекстаФормы",
        "DocumentJournal.КадровыеДокументы",
        "Role.ПолныеПрава");

    @Test
    public void commandParameterTypeNeedsReferencedExchangePlans() {
        String xml = "<CommandParameterType>"
            + "<v8:Type>cfg:ExchangePlanRef.Полный</v8:Type>"
            + "<v8:Type>d5p1:ExchangePlanRef.ПоОрганизации</v8:Type>"
            + "</CommandParameterType>";
        var result = ReferenceDependencyPlanner.select(
            ReferenceDependencyPlanner.referencedNames(xml), INVENTORY,
            List.of("CommonCommand.Синхронизировать"));
        assertEquals(List.of("ExchangePlan.Полный",
            "ExchangePlan.ПоОрганизации"), result);
    }

    @Test
    public void formAttributeTypeNeedsReferencedCatalog() {
        String xml = "<Attribute name=\"Доверитель\" id=\"10\"><Type>"
            + "<v8:Type>cfg:CatalogRef.Сотрудники</v8:Type></Type></Attribute>";
        var result = ReferenceDependencyPlanner.select(
            ReferenceDependencyPlanner.referencedNames(xml), INVENTORY,
            List.of("DataProcessor.ДокументооборотСКонтролирующимиОрганами",
                "DataProcessor.ДокументооборотСКонтролирующимиОрганами.Form.ПомощникМЧД"));
        assertEquals(List.of("Catalog.Сотрудники"), result);
    }

    @Test
    public void dcsAppearancePictureNeedsCommonPictureAndPayloadOnly() {
        String xml = "<dcscor:item><dcscor:parameter>Картинка</dcscor:parameter>"
            + "<dcscor:value xsi:type=\"v8ui:Picture\">"
            + "<xr:Ref>CommonPicture.УровеньДоступаПросмотр</xr:Ref>"
            + "<xr:LoadTransparent>true</xr:LoadTransparent></dcscor:value>"
            + "<dcscor:value xsi:type=\"v8ui:Picture\">"
            + "<xr:Ref>StdPicture.AppearanceCheckBox</xr:Ref></dcscor:value>"
            + "</dcscor:item>";
        var result = ReferenceDependencyPlanner.select(
            ReferenceDependencyPlanner.referencedNames(xml), INVENTORY,
            List.of("Report.АнализПравДоступа"));
        // Platform pictures are not metadata objects and never exported.
        assertEquals(List.of("CommonPicture.УровеньДоступаПросмотр",
            "CommonPicture.УровеньДоступаПросмотр.Picture"), result);
    }

    @Test
    public void onlyExactInventoryNamesAreAccepted() {
        String xml = "<v8:Type>cfg:CatalogRef.Несуществующий</v8:Type>"
            + "<TextColor>style:ЦветТекстаФормы</TextColor>"
            + "<Item>DocumentJournal.КадровыеДокументы</Item>"
            + "<Name>Справочник.Организации.Реквизит.ИНН</Name>"
            + "<Item>SomethingCatalog.Организации</Item>";
        var result = ReferenceDependencyPlanner.select(
            ReferenceDependencyPlanner.referencedNames(xml), INVENTORY, List.of());
        assertEquals(List.of("DocumentJournal.КадровыеДокументы",
            "StyleItem.ЦветТекстаФормы"), result);
    }

    @Test
    public void alreadyStagedOwnersAreNotExportedAgain() {
        String xml = "<v8:Type>cfg:CatalogRef.Сотрудники</v8:Type>"
            + "<v8:Type>cfg:CatalogObject.Организации</v8:Type>";
        var result = ReferenceDependencyPlanner.select(
            ReferenceDependencyPlanner.referencedNames(xml), INVENTORY,
            List.of("Catalog.Сотрудники.Form.ФормаЭлемента"));
        assertEquals(List.of("Catalog.Организации"), result);
    }

    @Test
    public void stagedDirectoryScanSkipsRightsAndManifest() throws Exception {
        Path root = Files.createTempDirectory("reference-planner-test-");
        try {
            Path forms = Files.createDirectories(root.resolve(
                "DataProcessors/Обработка/Forms/Форма/Ext"));
            Files.writeString(forms.resolve("Form.xml"),
                "<v8:Type>cfg:CatalogRef.Сотрудники</v8:Type>",
                StandardCharsets.UTF_8);
            Path roles = Files.createDirectories(root.resolve("Roles/Роль/Ext"));
            Files.writeString(roles.resolve("Rights.xml"),
                "<name>Catalog.Организации</name>", StandardCharsets.UTF_8);
            // Configuration root is transport context only, never scanned.
            Files.writeString(root.resolve("Configuration.xml"),
                "<DefaultRole>Role.ПолныеПрава</DefaultRole>", StandardCharsets.UTF_8);
            Path rootExt = Files.createDirectories(root.resolve("Ext"));
            Files.writeString(rootExt.resolve("CommandInterface.xml"),
                "<Command>Catalog.Организации.StandardCommand.OpenList</Command>",
                StandardCharsets.UTF_8);
            Files.writeString(root.resolve("ConfigDumpInfo.xml"),
                "<Metadata name=\"Report.АнализПравДоступа\"/>",
                StandardCharsets.UTF_8);
            var result = ReferenceDependencyPlanner.plan(root, INVENTORY,
                List.of("DataProcessor.Обработка", "Role.Роль"));
            assertEquals(List.of("Catalog.Сотрудники"), result);
            assertFalse(result.contains("Catalog.Организации"));
            assertTrue(ReferenceDependencyPlanner.plan(root, INVENTORY,
                List.of("Catalog.Сотрудники")).isEmpty());
        } finally {
            try (Stream<Path> files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
