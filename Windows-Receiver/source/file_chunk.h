// 同一绝对偏移可以安全重读。短读或暂时断网最多重试两次，租约变化时放弃旧请求。
/* fileget reads by absolute offset. Only retry reads, never writes or receipts. */
static unsigned char *read_file_chunk(CloudClient *c,const char *id,int offset,int wanted){
    c->updateOffset=offset;
    for(int attempt=0;attempt<3;attempt++){
        if(attempt)Sleep(250*attempt);
        if(c->generation!=__atomic_load_n(&cloudGeneration,__ATOMIC_ACQUIRE))break;
        unsigned char *data=NULL;
        int count=0;
        int code=cloud_call(c,"fileget",id,wanted,&data,&count);
        if(code==200&&count==wanted)return data;
        free(data);
        if(code!=0&&code!=200&&code!=408&&code!=502&&code!=503&&code!=504)break;
    }
    return NULL;
}
