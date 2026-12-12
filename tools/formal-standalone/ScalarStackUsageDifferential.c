#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
int chain(int64_t *, int64_t);
int branch(int64_t *, int64_t, int64_t);
static const int64_t vals[]={INT64_MIN,INT64_MIN+1,-256,-1,0,1,255,256,INT64_MAX-256,INT64_MAX-255,INT64_MAX-254,INT64_MAX-1,INT64_MAX};
static const int64_t sentinel=INT64_C(123456789);
int main(void){
 unsigned cases=0, traps=0;
 for(size_t i=0;i<sizeof vals/sizeof *vals;i++){
   int64_t x=vals[i],out=sentinel;
   __int128 expected=(__int128)x+255;
   int want=expected>INT64_MAX?70:0;
   int got=chain(&out,x);
   if(got!=want || out!=(want?sentinel:(int64_t)expected)) return 1;
   cases++; traps+=(want!=0);
   for(size_t j=0;j<sizeof vals/sizeof *vals;j++){
     int64_t y=vals[j];out=sentinel;
     __int128 sum=(__int128)x+y;
     want=(sum>INT64_MAX || sum<INT64_MIN)?70:0;
     expected=(x==y)?0:x;
     got=branch(&out,x,y);
     if(got!=want || out!=(want?sentinel:(int64_t)expected)) return 2;
     cases++;traps+=(want!=0);
   }
 }
 printf("NATIVE_STACK_DIFFERENTIAL_PASS cases=%u traps=%u\n",cases,traps);
 return 0;
}
