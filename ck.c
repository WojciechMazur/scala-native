#include <stdio.h>
#include <time.h>
#include <unistd.h>
int main(){int id[]={CLOCK_REALTIME,CLOCK_MONOTONIC,CLOCK_MONOTONIC_RAW,CLOCK_BOOTTIME};const char*n[]={"real","mono","raw","boot"};
for(int k=0;k<4;k++){struct timespec a,r,b;int e=clock_gettime(id[k],&a);clock_getres(id[k],&r);usleep(100000);clock_gettime(id[k],&b);long same=0,dec=0;struct timespec p=b,q;for(int i=0;i<200000;i++){clock_gettime(id[k],&q);long d=(q.tv_sec-p.tv_sec)*1000000000L+q.tv_nsec-p.tv_nsec;if(!d)same++;if(d<0)dec++;p=q;}
printf("%s id=%d rc=%d %ld.%09ld slept %.3fms res=%ldns same=%ld back=%ld\n",n[k],id[k],e,(long)a.tv_sec,a.tv_nsec,((b.tv_sec-a.tv_sec)*1e9+b.tv_nsec-a.tv_nsec)/1e6,r.tv_nsec,same,dec);}}
