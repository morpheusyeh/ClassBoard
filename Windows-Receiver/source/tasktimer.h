// 先持久化任务领取状态再执行展示，避免白板在播放途中重启后重复播报。
/* Claim each item durably before displaying it, so a crash cannot replay a notice. */
static U missedThrough;
static void tick_queue(void){
    if(noticeDevice){if(noticeHeader.flags&1)finish_notice();else return;}
    if(clockEnd)paint_clock();
    check_receipt();
    U now=plan_time();if(!now||!planReady){scene_tick();return;}
    if(!missedThrough)missedThrough=lastTick;
    if(now>lastTick&&now-lastTick>60){missedThrough=now-1;if(activeTask[0])hide_message();}
    lastTick=now;
    repeat_tick();scene_tick();
    if(activeTask[0]){
        if(GetTickCount64()<taskEnd||(outputDevice&&!output_finished()))return;
        hide_message();
    }
    if(!plan.count||plan.tasks[0].due>now)return;
    BoardTask t=plan.tasks[0];int missed=t.due<=missedThrough;
    candidate=plan;remove_task(&candidate,0);sprintf(candidate.last,"%s",missed?"missed":"started");
    Series series;U again=0;
    if(load_series(&t,&series)){
        for(U k=0;k<series.count;k++)if(series.dates[k]>t.due&&series.dates[k]>now){again=series.dates[k];break;}
    }
    if(again){
        U i=candidate.count++;while(i&&candidate.tasks[i-1].due>again){candidate.tasks[i]=candidate.tasks[i-1];i--;}
        candidate.tasks[i]=t;candidate.tasks[i].due=again;
    }
    if(!commit_plan())return;
    if(missed){if(!again)discard_slot(t.slot);return;}
    char name[20];slot_name(name,t.slot);unsigned char *data=malloc(t.bytes+1);
    int code=503;Command cmd={0};cmd.action=task_content(t.kind);cmd.revision=revision;cmd.data=data;cmd.size=(int)t.bytes;
    if(data&&read_file(name,data,t.bytes)==1){
        data[t.bytes]=0;if(valid_task_data(t.kind,data,t.bytes)){scheduledId=t.id;code=handle(&cmd);scheduledId=0;}
    }
    free(data);if(!again)discard_slot(t.slot);
    if(code!=200){
        candidate=plan;sprintf(candidate.last,"%s",!strcmp(cmd.result,"voice")?"voice":!strcmp(cmd.result,"sound")?"sound":"failed");
        commit_plan();return;
    }
    if(task_feedback(t.kind)){
        open_question(L"已收到",L"需要讲解","已收到","需要讲解");
        if(cmd.action==A_PHOTO||cmd.action==A_AUDIO)
            sprintf(questionTitle,"%s",cmd.action==A_PHOTO?"图片":"语音");
        memcpy(questionTask,t.id,sizeof t.id);
        questionDue=t.due;
        InvalidateRect(overlay,0,1);
    }
    memcpy(activeTask,t.id,sizeof t.id);
    uint64_t ms=t.hold*1000u;
    if(sound&&le32(sound+28)){
        uint64_t audio=(uint64_t)le32(sound+40)*1000/le32(sound+28)+200;
        if(audio>ms)ms=audio;
    }
    taskEnd=GetTickCount64()+ms;
}
static void task_tick(void){if(!planBusy){planBusy=1;tick_queue();planBusy=0;}}
