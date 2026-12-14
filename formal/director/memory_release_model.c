#include <assert.h>
#include <stdbool.h>
#include <stdio.h>
int main(void) {
    for (int local0 = 0; local0 <= 64; ++local0) {
        for (int total0 = 0; total0 <= 64; ++total0) {
            for (int fail = 0; fail <= 1; ++fail) {
                int local = local0, total = total0;
                bool sealed = false, released = false, uncertain = false;
                for (int attempt = 0; attempt < 3; ++attempt) {
                    if (!released && !uncertain) {
                        sealed = true;
                        if (fail || total < local) uncertain = true;
                        else { total -= local; local = 0; released = true; }
                    }
                    assert(sealed && (released != uncertain));
                    assert(uncertain ? local == local0 && total == total0 : local == 0 && total == total0 - local0);
                    printf("%d,%d,%d,%d;", local, total, released, uncertain);
                }
                putchar('\n');
            }
        }
    }
    return 0;
}
