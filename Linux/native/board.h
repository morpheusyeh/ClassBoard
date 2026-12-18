// 请求缓冲区与响应对象跨越解析、分派和发送三个阶段。二进制内容按 length 传递，不能依赖字符串结束符。
#ifndef CLASSBOARD_H
#define CLASSBOARD_H
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>
#define INBOX_IMAGE_LIMIT (8u * 1024u * 1024u)
#define FILE_CHUNK 1048576u
#define MEDIA_LIMIT (64u * 1024u * 1024u)
typedef struct {
    char method[8], path[160], device[65], epoch[33], token[33], client[4], rev[20];
    char cookie[1024], admin_header[4], peer[48], real_ip[48], host[128], origin[180],features[40], composer[8], board_version[32];
    unsigned char *body;
    size_t length;
    int close_conn;
} Request;
typedef struct { int code; char *type; unsigned char *data; size_t length; char extra[240]; int allow_worklet; char file_path[128]; size_t file_offset; } Reply;
typedef struct { char ip[16], public_ip[16]; int port; } Network;
extern Network network;
extern pthread_mutex_t settings_lock;
extern const char *dbpath;
int database_command(const char *source,const char *dest);
double now(void);
void random_hex(char *out, int bytes);
int is_hex(const char *s, size_t n);
int identifier(const char *s);
int room_id(const char *s);
int good_label(const char *s);
int constant_equal(const char *a,const char *b);
Reply message(int code,const char *text);
Reply bytes(int code,const char *type,const void *data,size_t n);
Reply asset(const char *name);
int storage_open(void);
int room_save(const char *id,const char *label,const char *import_key,int create);
int room_key(const char *id,char out[65]);
int board_has_account(const char *room);
int board_password_save(const char *room,const char *password);
int board_authenticate(const char *room,const char *password,char key[65]);
void revoke_board_session(const char *room);
char *room_list(const char *user);
char *inbox_heads(const char *user);
char *user_list(void);
int account_save(const char *name,const char *password,const char *rooms,int enabled,int create,int admin);
int account_register(const char *name,const char *password,char token[33]);
char *teacher_owned_rooms(const char *user);
int teacher_room_create(const char *user,const char *id,const char *label,const char *password);
int teacher_room_rename(const char *user,const char *id,const char *label);
int teacher_board_password_save(const char *user,const char *id,const char *password);
int teacher_room_delete(const char *user,const char *id);
int authenticate(const char *name,const char *password,int admin,char token[33]);
int permitted(const char *token,const char *room,int admin,char user[32]);
void logout(const char *token);
int config_load(Network *cfg);
int config_store(const Network *cfg);
int change_listener(const char *ip,const char *port,char *why,size_t size);
Reply board_event(Request *r,const char *room,int feedback);
Reply message_policy(Request *r,const char *room);
int room_message_blocked(const char *room);
Reply board_image_event(Request *r,const char *room);
Reply save_teacher_reply(Request *r,const char *room,int display);
Reply clear_conversation(const Request *r,const char *room,const char *user);
Reply reply_stamp(const char *room,const char *user);
Reply teacher_reply_history(const char *room,const char *user,int receipts,long long before);
Reply board_replies(const char *room);
Reply board_conversation(const char *room,const Request *r);
Reply mark_board_replies_read(const Request *r,const char *room);
Reply room_inbox(const char *room,const char *user,int images,long long before);
Reply delete_inbox_entry(Request *r,const char *room,const char *user);
Reply inbox_image(Request *r,const char *room);
Reply bark_settings(Request *r);
Reply dispatch(Request *r);
void expire_classroom_files(double time);
int active_board_session(const char *room,const char *epoch);
Reply classroom_file(Request *r,const char *room,int board,const char *action);
Reply room_request(Request *r,const char *room,const char *channel,const char *action);
int call_auth(Request *,const char *,const char *);
Reply call_request(Request *,const char *,const char *,const char *);
int room_start_call(const char *,const char *,int);
void call_abort(const char *,const char *);
Reply defer_message(Request *,const char *,const char *,int);
Reply claim_pending(const char *,int);
int quiet_period(const char *);
Reply quiet_setting(Request *,const char *);
int allowed_large(Request *r);
int receiver_release_hash(char out[65]);
Reply runtime_summary(void);
int bark_backlog(void);
#endif
