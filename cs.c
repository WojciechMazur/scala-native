#define _GNU_SOURCE
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdatomic.h>
#include <time.h>
#include <unistd.h>
#include <errno.h>
#define N 12
static unsigned rnd(unsigned*s){*s=*s*1103515245u+12345u;return (*s>>8);}
static double now(void){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return t.tv_sec+t.tv_nsec/1e9;}
static struct S{pthread_mutex_t m;pthread_cond_t c;_Atomic double since;_Atomic long off;atomic_long n;}s[N];
static int clk; static int signals; static atomic_int stop;
static void*waiter(void*p){struct S*x=p;unsigned r=(unsigned)(long)p;while(!stop){
 long off=(long)(rnd(&r)%3000000)-500000; struct timespec d;clock_gettime(clk,&d);d.tv_nsec+=off;if(d.tv_nsec>=1000000000){d.tv_sec++;d.tv_nsec-=1000000000;}if(d.tv_nsec<0){d.tv_sec--;d.tv_nsec+=1000000000;}
 pthread_mutex_lock(&x->m);x->off=off;x->since=now();int w=pthread_cond_timedwait(&x->c,&x->m,&d);x->since=0;pthread_mutex_unlock(&x->m);if(w&&w!=ETIMEDOUT)printf("err %d\n",w);x->n++;}return 0;}
static void*sig(void*p){unsigned r=7;while(!stop){struct S*x=&s[rnd(&r)%N];pthread_mutex_lock(&x->m);pthread_cond_signal(&x->c);pthread_mutex_unlock(&x->m);if(rnd(&r)%8==0)usleep(50);}return 0;}
int main(int c,char**v){clk=c>1&&*v[1]=='r'?CLOCK_REALTIME:CLOCK_MONOTONIC;signals=c>2;int secs=6;
 pthread_condattr_t a;pthread_condattr_init(&a);pthread_condattr_setclock(&a,clk);pthread_t t;
 for(int i=0;i<N;i++){pthread_mutex_init(&s[i].m,0);pthread_cond_init(&s[i].c,&a);}
 for(int i=0;i<N;i++)pthread_create(&t,0,waiter,&s[i]);if(signals)pthread_create(&t,0,sig,0);
 sleep(secs);int stuck=0;long n=0;for(int i=0;i<N;i++){double q=s[i].since;n+=s[i].n;if(q&&now()-q>1){stuck++;printf("  stuck off=%ldns for %.1fs\n",(long)s[i].off,now()-q);}}
 printf("clock=%s signals=%d waits=%ld stuck=%d/%d\n",clk==CLOCK_REALTIME?"real":"mono",signals,n,stuck,N);fflush(stdout);_exit(stuck);}
