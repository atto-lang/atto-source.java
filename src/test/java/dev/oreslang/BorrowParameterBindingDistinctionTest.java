package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Mutable bindings and mutable borrowed referents are distinct capabilities. */
final class BorrowParameterBindingDistinctionTest {
    private static final String BOX = """
            define class Box as
              pub let int value = 0;
            end
            """;

    private static void admits(String source) {
        assertDoesNotThrow(() ->
                OwnershipChecker.check(TypeChecker.check(Parser.parse(BOX + source))));
    }

    private static void rejects(String source) {
        assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(BOX + source))));
    }

    @Test
    void exclusiveBorrowMutatesReferentWithoutRebinding() {
        admits("""
                fnc change(borrow mut Box s): void {
                  s.value = s.value + 1;
                  return;
                }
                pub fnc main(): int {
                  val Box box = new Box();
                  change(rt mut borrow box);
                  return box.value;
                }
                """);
        rejects("""
                fnc invalid(borrow mut Box s): void {
                  set s <- new Box();
                  return;
                }
                """);
    }

    @Test
    void sharedBorrowCannotWriteAndOwnedMutableParameterCanRebind() {
        rejects("""
                fnc invalid(borrow Box s): void {
                  s.value = 1;
                  return;
                }
                """);
        admits("""
                fnc valid(Box mut s): int {
                  set s <- new Box();
                  return s.value;
                }
                """);
    }

    @Test
    void borrowedParameterCannotAlsoRequestMutableBinding() {
        rejects("""
                fnc invalid(borrow mut Box mut s): void {
                  return;
                }
                """);
        rejects("""
                fnc invalid(borrow Box mut s): void {
                  return;
                }
                """);
    }

    @Test
    void pipeLambdaShorthandsKeepDistinctAstCapabilities() {
        Ast.Program program = Parser.parse("""
                fnc sample(): void {
                  const fnc first = |mut s| -> { return; };
                  const fnc second = |borrow mut s| -> { return; };
                  return;
                }
                """);
        Ast.FunctionDecl function = (Ast.FunctionDecl) program.modules()
                .getFirst().declarations().getFirst();
        Ast.LambdaExpr rebindable = (Ast.LambdaExpr)
                ((Ast.BindingStmt) function.body().get(0)).initializer();
        Ast.LambdaExpr borrowed = (Ast.LambdaExpr)
                ((Ast.BindingStmt) function.body().get(1)).initializer();
        Ast.Param mutableName = rebindable.parameters().getFirst();
        Ast.Param mutableLoan = borrowed.parameters().getFirst();

        assertTrue(mutableName.mutable());
        assertFalse(mutableName.type().isBorrow());
        assertFalse(mutableLoan.mutable());
        assertTrue(mutableLoan.type().isBorrow());
        assertTrue(mutableLoan.type().mutableBorrow());
        assertEquals("$infer$", mutableLoan.type().borrowedTarget().name());
    }

    @Test
    void contextualMutableBorrowCannotBeForgedFromSharedCallbackType() {
        // The checker must not infer an exclusive loan from an expected shared borrow.
        rejects("""
                fnc invalid(): void {
                  val Fnc<borrow Box, void> handler =
                    |borrow mut s| -> void { return; };
                  return;
                }
                """);
    }

    @Test
    void inferredLoansAndMutableBindingsNeedTypedCallbackContext() {
        IllegalArgumentException loan = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(BOX + """
                        fnc invalid(): void {
                          val callback = |borrow mut s| -> void { return; };
                          return;
                        }
                        """)));
        assertTrue(loan.getMessage().contains("proven typed callable contract"),
                loan.getMessage());

        IllegalArgumentException binding = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(BOX + """
                        fnc invalid(): void {
                          val callback = |mut s| -> void { return; };
                          return;
                        }
                        """)));
        assertTrue(binding.getMessage().contains("typed callable contract"),
                binding.getMessage());
    }

    @Test
    void borrowedParametersCannotBeMovedOrReturnedAsOwners() {
        rejects("""
                fnc invalid(borrow mut Box s): Box {
                  return rt take(s);
                }
                """);
        rejects("""
                fnc invalid(borrow mut Box s): Box {
                  return s;
                }
                """);
    }

    @Test
    void actorStateIsStillFailClosedUntilSealedLoweringExists() {
        // Main now parses `state { }` into sealed AST; the type checker is the
        // fail-closed gate (sealed state / critical method lowering unsupported).
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define actor Writer as
                          state {
                            let int generation = 1;
                          }
                          critical seal(): void {
                            self.handle_state(|borrow mut s| -> {
                              s.generation = 2;
                            });
                            return;
                          }
                        end
                        """)));
        assertTrue(failure.getMessage().contains("LOWERING_UNSUPPORTED"),
                failure.getMessage());
    }

    @Test
    void synchronousBorrowCallbackCannotInheritSuspensionFromEnclosingFunction() {
        IllegalArgumentException indirect = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(BOX + """
                        suspends fnc slow(): void { return; }
                        suspends fnc invalid(): void {
                          val Fnc<borrow mut Box, void> callback =
                            |borrow mut s| -> void {
                              slow();
                              return;
                            };
                          return;
                        }
                        """)));
        assertTrue(indirect.getMessage().contains("requires an async or suspends caller"),
                indirect.getMessage());

        admits("""
                suspends fnc slow(): void { return; }
                suspends fnc valid(): void {
                  val Fnc<borrow mut Box, void> callback =
                    |borrow mut s| -> void {
                      s.value = 42;
                      return;
                    };
                  slow();
                  return;
                }
                """);
    }

    @Test
    void borrowParameterDoesNotCrossAwaitInTypedCallback() {
        rejects("""
                async fnc load(): int { return 1; }
                async fnc invalid(): void {
                  val Fnc<borrow mut Box, void> callback =
                    |borrow mut s| -> void {
                      s.value = await load();
                      return;
                    };
                  return;
                }
                """);
    }

    @Test
    void typedCallbackCanInferBorrowedReferentWithoutMakingBindingReassignable() {
        admits("""
                fnc valid(): void {
                  val Fnc<borrow mut Box, void> handler =
                    |borrow mut s| -> void {
                      s.value = s.value + 1;
                      return;
                    };
                  return;
                }
                """);
        rejects("""
                fnc invalid(): void {
                  val Fnc<borrow mut Box, void> handler =
                    |borrow mut s| -> void {
                      set s <- new Box();
                      return;
                    };
                  return;
                }
                """);
    }
}
