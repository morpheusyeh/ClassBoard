#ifndef CLASSBOARD_APPEARANCE_H
#define CLASSBOARD_APPEARANCE_H

#define UI_CANVAS RGB(244,248,250)
#define UI_INK RGB(22,39,51)
#define UI_MUTED RGB(68,87,102)
#define UI_ACCENT RGB(24,91,144)
#define UI_MEDIA RGB(13,19,25)
#define UI_MEDIA_BAR RGB(26,38,48)
#define UI_MEDIA_MUTED RGB(179,194,207)
#define UI_MEDIA_ACCENT RGB(121,192,234)

static void ui_round(H dc,Rect r,int diameter,U color){
    H brush=CreateSolidBrush(color);
    if(!brush)return;
    H oldBrush=SelectObject(dc,brush),oldPen=SelectObject(dc,GetStockObject(8));
    RoundRect(dc,r.left,r.top,r.right,r.bottom,diameter,diameter);
    SelectObject(dc,oldPen);
    SelectObject(dc,oldBrush);
    DeleteObject(brush);
}

static void ui_panel(H dc,Rect bounds,int header){
    solid(dc,&bounds,UI_CANVAS);
    for(int band=0;band<12;band++){
        Rect tint=rect(0,header*band/12,bounds.right,header*(band+1)/12);
        solid(dc,&tint,RGB(223+band,239+band/2,246+band/3));
    }
    Rect baseline=rect(0,header,bounds.right,header+1);
    solid(dc,&baseline,RGB(214,228,236));
}

#endif
