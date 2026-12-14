// 模拟发布线程持锁校验大包。若轮询也需要发布锁，本测试将超时退出。
#include <assert.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include "../Linux/native/board.h"
#include "../Linux/native/release.h"

int main(void){
    char hash[65],expected[65];
    memset(expected,'a',64);
    expected[64]=0;
    memcpy(cached_receiver_hash,expected,65);
    cached_receiver_loaded=1;
    pthread_mutex_lock(&release_lock);
    alarm(3);
    assert(receiver_release_hash(hash));
    assert(strcmp(hash,expected)==0);
    alarm(0);
    pthread_mutex_unlock(&release_lock);
    puts("PASS: cached receiver hash available during package validation");
}
