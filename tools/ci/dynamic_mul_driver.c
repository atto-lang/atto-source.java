#include <stdint.h>
#include <inttypes.h>
#include <stdio.h>
extern int64_t atto_guest(int64_t, int64_t);
int main(void) {
    int64_t a,b;
    int n;
    while ((n=scanf("%" SCNd64 " %" SCNd64,&a,&b))==2)
        printf("%" PRId64 "\n",atto_guest(a,b));
    return n==EOF ? 0 : 65;
}
