package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import org.junit.jupiter.api.Test;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

final class AstOwnershipReflectionMetadataTest {
    @Test
    void everyAstRecordAccessorHasExactlyScopedNativeMetadata() throws Exception {
        String expected = Arrays.stream(Ast.class.getDeclaredClasses())
                .filter(Class::isRecord)
                .sorted(Comparator.comparing(Class::getName))
                .map(type -> {
                    String methods = Arrays.stream(type.getRecordComponents())
                            .map(RecordComponent::getName)
                            .sorted()
                            .map(name -> "{\"name\":\"" + name + "\",\"parameterTypes\":[]}")
                            .collect(Collectors.joining(","));
                    return "  {\"name\":\"" + type.getName()
                            + "\",\"allRecordComponents\":true,\"allDeclaredConstructors\":true,\"methods\":[" + methods + "]}";
                })
                .collect(Collectors.joining(",\n", "[\n", "\n]\n"));
        assertEquals(expected, Files.readString(Path.of("src/main/resources/META-INF/native-image/dev.oreslang/ast-record-ownership/reflect-config.json")));
    }

    @Test
    void ownershipTraversalStillDistinguishesFieldWritesFromReads() {
        var field = new Ast.MemberExpr(new Ast.NameExpr("self"), "value");
        var read = new Ast.ReturnStmt(field);
        var write = new Ast.ExprStmt(new Ast.AssignExpr(field, new Ast.LiteralExpr(1L)));
        assertFalse(OwnershipChecker.assignsSelfField(List.of(read)));
        assertTrue(OwnershipChecker.assignsSelfField(List.of(write)));
        assertTrue(OwnershipChecker.assignsSelfField(List.of(new Ast.BlockStmt(List.of(write)))));
        assertFalse(OwnershipChecker.assignsSelfField(List.of(
                new Ast.ExprStmt(new Ast.AssignExpr(
                        new Ast.MemberExpr(new Ast.NameExpr("other"), "value"),
                        new Ast.LiteralExpr(1L))))));
    }
}
