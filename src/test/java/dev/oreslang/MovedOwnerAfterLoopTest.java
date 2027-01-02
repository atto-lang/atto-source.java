package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A loop may replace an owner that was moved, but only the paths that get there have the new one. */
final class MovedOwnerAfterLoopTest {
    private static void check(String afterMove) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse("""
                define class C as
                  pub let int x = 1;
                end
                fnc eat(rebind C c): int { return c.x; }
                pub fnc main(): int {
                  let mut C c = new C();
                  let int k = eat(take! c);
                """ + afterMove + "\n}\n")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "while k > 5 { c = new C(); k = 0; } return c.x;",
        "for (let int i = 5; i < k; set i <- i + 1) { set c <- new C(); } return c.x;",
        "loop { if k > 0 then break; fi c = new C(); } return c.x;",
        "while k > 0 { while k > 3 { c = new C(); k = 0; } k = k - c.x; } return k;",
        "do { if k > 0 then break; fi c = new C(); } while (k < 3); return c.x;",
        "do { k = k + 1; if k > 1 then continue; fi c = new C(); } while (k < c.x); return k;",
        "for (let int i = 0; i < 3; set i <- i + c.x) { if i > 0 then continue; fi set c <- new C(); } return k;",
    })
    void aPathWithoutTheNewOwnerKeepsItMoved(String body) {
        var error = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(error.getMessage().contains("E_MOVED"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "loop { c = new C(); if k > 0 then break; fi } return c.x;",
        "do { c = new C(); k = k + 1; } while (k < 3); return c.x;",
        "for (let int i = 0; ; set i <- i + 1) { set c <- new C(); if i > 2 then break; fi } return c.x;",
        "while k < 5 { c = new C(); k = k + c.x; } return k;",
        "while k > 5 { k = 0; } c = new C(); return c.x;",
    })
    void everyPathWithTheNewOwnerMayUseIt(String body) {
        assertDoesNotThrow(() -> check(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "if k > 5 then c = new C(); else c = new C(); fi return c.x;",
        "if k > 5 then c = new C(); elif k > 3 then return k; else c = new C(); fi return c.x;",
        "switch k over { case 1: c = new C(); default: c = new C(); } return c.x;",
        "c = new C(); while k < 9 { k = k + 1; if k > 3 then k = k + eat(take! c); break; fi } return k;",
        "while k < 9 { let mut C d = new C(); set k <- k + 1; if k > 3 then set k <- k + eat(take! d); break; fi set k <- k + d.x; } return k;",
        "while k < 9 { let mut C d = new C(); set k <- k + 1; if k > 3 then set k <- k + eat(take! d); continue; fi set k <- k + d.x; } return k;",
        "c = new C(); if k > 6 then try { throw new Error(\"s\"); } catch (Error e) { return eat(take! c); } fi return c.x;",
        "c = new C(); try { if k > 6 then k = eat(take! c); throw new Error(\"s\"); fi } catch (Error e) { c = new C(); } return c.x;",
        "c = new C(); try { k = k + 1; } catch (Error e) { return eat(take! c); } return c.x;",
        "set c <- new C(); try { match k over on 1 -> { set k <- 2; } on _ -> { set k <- eat(take! c); throw new Error(\"s\"); } end set k <- k + c.x; } catch (Error e) { set k <- 1; } return k;",
        "while k < 9 { let mut C d = new C(); set k <- k + 1; match k over on 3 -> { set k <- k + eat(take! d); break; } on _ -> { } end set k <- k + d.x; } return k;",
        "c = new C(); try { if k > 6 then k = eat(take! c); return k; fi } catch (Error e) { c = new C(); } finally { k = k + 1; } return c.x;",
        "c = new C(); try { if k > 6 then k = eat(take! c); return k; fi } catch (Error e) { k = 1; } finally { c = new C(); } return c.x;",
    })
    void onlyPathsThatContinueCountAfterABranch(String body) {
        assertDoesNotThrow(() -> check(body));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "if k > 5 then c = new C(); fi return c.x;",
        "if k > 5 then c = new C(); elif k > 3 then c = new C(); fi return c.x;",
        "switch k over { case 1: c = new C(); default: k = 0; } return c.x;",
        "try { c = new C(); } catch (e) { k = 2; } return c.x;",
        "c = new C(); while k < 9 { k = k + 1; if k > 3 then k = k + eat(take! c); continue; fi } return k;",
        "c = new C(); while k < 9 { k = k + 1; if k > 3 then k = k + eat(take! c); break; fi } return c.x;",
        "c = new C(); try { if k > 6 then k = eat(take! c); throw new Error(\"s\"); fi } catch (Error e) { k = k + c.x; } return k;",
        "c = new C(); try { k = eat(take! c); } catch (Error e) { c = new C(); } return c.x;",
        "c = new C(); try { if k > 6 then k = eat(take! c); return k; fi } catch (Error e) { c = new C(); } finally { k = k + c.x; } return k;",
        "c = new C(); while k < 9 { k = k + 1; try { if k > 3 then k = eat(take! c); break; fi } catch (Error e) { c = new C(); } finally { k = k + c.x; } } return k;",
        "c = new C(); try { k = k + 1; } catch (Error e) { k = eat(take! c); return k; } finally { k = k + c.x; } return k;",
        "c = new C(); try { if k > 6 then k = eat(take! c); return k; fi } catch (Error e) { c = new C(); } finally { c = new C(); k = eat(take! c); } return c.x;",
    })
    void onePathWithTheMovedOwnerIsEnough(String body) {
        var error = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(error.getMessage().contains("E_MOVED"), error::getMessage);
    }
}
