package io.github.modao7067.luma.root;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.*;
import com.termux.terminal.TerminalSession;
import com.termux.view.LumaHapticsPrefs;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RootTerminalHeader extends LinearLayout {
    interface TabActions {
        void select(TerminalSession session);
        void reselect(TerminalSession session);
        void manage(TerminalSession session);
    }

    private static final Pattern DEFAULT_NAME = Pattern.compile("(窗口|Window) ([0-9]+)");
    private static final Pattern TMUX_WRAPPED = Pattern.compile("^.*?\\s-\\s\"(.+)\"$");
    private static final Pattern SHELL_TITLE = Pattern.compile("^[^@\\s]+@[^:\\s]+:\\s*(.*)$");

    final ImageButton back,newWindow,settings;
    final TextView title;
    private final LinearLayout titleGroup;
    private final HorizontalScrollView tabScroll;
    private final LinearLayout tabRow;
    private final TextView offline;
    private final IdentityHashMap<TerminalSession,Tab> tabs=new IdentityHashMap<>();
    private final List<TerminalSession> shownWindows=new ArrayList<>();
    private final List<String> shownLabels=new ArrayList<>();
    private TerminalSession shownCurrent;
    private TabActions actions;
    private boolean locked;
    private boolean tabsVisible;
    private boolean activityActive = true;

    RootTerminalHeader(Context context,boolean managed){
        super(context);setGravity(Gravity.CENTER_VERTICAL);setBaselineAligned(false);
        setPadding(dp(managed?2:6),0,dp(2),0);setBackgroundColor(Color.TRANSPARENT);
        back=managed?button(new ToolbarIcon(ToolbarIcon.Kind.BACK)):null;
        if(back!=null){back.setContentDescription(com.termux.terminal.LumaLang.tr("返回会话","Back to session"));addView(back);}

        title=new TextView(context);title.setText("");title.setTextColor(LumaUi.TEXT_PRIMARY);title.setTextSize(13f);
        title.setTypeface(LumaUi.MEDIUM);title.setSingleLine(true);title.setIncludeFontPadding(false);
        title.setEllipsize(TextUtils.TruncateAt.END);title.setGravity(Gravity.CENTER_VERTICAL);
        titleGroup=new LinearLayout(context);titleGroup.setGravity(Gravity.CENTER_VERTICAL);titleGroup.setBaselineAligned(false);
        titleGroup.setPadding(dp(6),0,0,0);
        titleGroup.addView(title,new LinearLayout.LayoutParams(-2,-1));
        titleGroup.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int max=Math.max(1,r-l-v.getPaddingLeft());if(title.getMaxWidth()!=max)title.setMaxWidth(max);
        });
        addView(titleGroup,new LinearLayout.LayoutParams(0,-1,1f));

        tabScroll=new HorizontalScrollView(context);tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tabRow=new LinearLayout(context);tabRow.setGravity(Gravity.CENTER_VERTICAL);tabRow.setBaselineAligned(false);
        tabScroll.addView(tabRow,new FrameLayout.LayoutParams(-2,-1));
        tabScroll.setVisibility(View.GONE);
        addView(tabScroll,new LinearLayout.LayoutParams(0,-1,1f));

        offline=new TextView(context);offline.setText(com.termux.terminal.LumaLang.tr("未连接","Offline"));
        offline.setTextColor(LumaUi.DANGER);offline.setTextSize(11.5f);offline.setTypeface(LumaUi.MEDIUM);
        offline.setGravity(Gravity.CENTER);offline.setIncludeFontPadding(false);offline.setPadding(dp(8),0,dp(8),0);
        offline.setBackground(LumaUi.rippleSurface(LumaUi.DANGER_SURFACE,0x22ffffff,dp(8),0,0));
        offline.setVisibility(View.GONE);
        LinearLayout.LayoutParams offlineLp=new LinearLayout.LayoutParams(-2,dp(22));offlineLp.leftMargin=dp(4);offlineLp.gravity=Gravity.CENTER_VERTICAL;
        addView(offline,offlineLp);

        newWindow=button(new ToolbarIcon(ToolbarIcon.Kind.PLUS));
        newWindow.setContentDescription(com.termux.terminal.LumaLang.tr("新建窗口","New window"));
        newWindow.setVisibility(View.GONE);addView(newWindow);
        settings=managed?null:button(new ToolbarIcon(ToolbarIcon.Kind.MORE));
        if(settings!=null){settings.setContentDescription(com.termux.terminal.LumaLang.tr("更多选项","More options"));addView(settings);}
    }

    void setTabActions(TabActions value){actions=value;}

    void setOfflineAction(View.OnClickListener listener){offline.setOnClickListener(listener);}

    void setBackendConnected(boolean connected){offline.setVisibility(connected||locked?View.GONE:View.VISIBLE);}

    void setActivityActive(boolean active){
        activityActive=active;
        for(Tab tab:tabs.values())tab.dot.setActivityActive(active);
    }

    void onSessionOutput(TerminalSession session){
        Tab tab=tabs.get(session);
        if(tab!=null)tab.dot.onOutput(session);
    }

    void setSessionLocked(boolean value){
        locked=value;
        title.setClickable(!value);title.setLongClickable(!value);
        applyMode();
    }

    void showWindows(List<TerminalSession> windows,TerminalSession current){
        boolean visible=!locked&&!windows.isEmpty();
        if(visible!=tabsVisible){tabsVisible=visible;applyMode();}
        if(!visible){clearTabs();return;}
        List<String> labels=new ArrayList<>(windows.size());
        for(TerminalSession window:windows)labels.add(label(window));
        if(!windows.equals(shownWindows)||!labels.equals(shownLabels)||current!=shownCurrent)rebuildTabs(windows,labels,current);
        else for(TerminalSession window:windows)refreshTab(window);
    }

    static String label(TerminalSession window){
        String name=window.mSessionName==null?"":window.mSessionName;
        Matcher defaultName=DEFAULT_NAME.matcher(name);
        if(!defaultName.matches())return name;
        String index=defaultName.group(2);
        String programTitle=shortTitle(window.getTitle());
        return programTitle==null?("#"+index):(index+" · "+programTitle);
    }

    static String shortTitle(String raw){
        if(raw==null)return null;
        String text=raw.trim();
        if(text.isEmpty())return null;
        Matcher tmux=TMUX_WRAPPED.matcher(text);
        if(tmux.matches())text=tmux.group(1).trim();
        Matcher shell=SHELL_TITLE.matcher(text);
        if(shell.matches())text=shell.group(1).trim();
        if(text.startsWith("/")||text.startsWith("~")){
            if(text.equals("~")||text.equals("/"))return text;
            while(text.length()>1&&text.endsWith("/"))text=text.substring(0,text.length()-1);
            int slash=text.lastIndexOf('/');
            text=slash>=0?text.substring(slash+1):text;
        }
        return text.isEmpty()?null:text;
    }

    private void applyMode(){
        boolean showTabs=tabsVisible&&!locked;
        tabScroll.setVisibility(showTabs?View.VISIBLE:View.GONE);
        titleGroup.setVisibility(showTabs?View.GONE:View.VISIBLE);
        newWindow.setVisibility(locked?View.GONE:View.VISIBLE);
        if(locked)offline.setVisibility(View.GONE);
    }

    private void clearTabs(){
        tabRow.removeAllViews();tabs.clear();shownWindows.clear();shownLabels.clear();shownCurrent=null;
    }

    private void rebuildTabs(List<TerminalSession> windows,List<String> labels,TerminalSession current){
        clearTabs();
        View selected=null;
        for(int i=0;i<windows.size();i++){
            TerminalSession window=windows.get(i);
            Tab tab=new Tab(getContext(),window,labels.get(i),window==current);
            tabs.put(window,tab);
            tabRow.addView(tab,new LinearLayout.LayoutParams(-2,-1));
            if(window==current)selected=tab;
        }
        shownWindows.addAll(windows);shownLabels.addAll(labels);shownCurrent=current;
        if(selected!=null){
            View target=selected;
            tabScroll.post(()->{
                int left=target.getLeft()-dp(16),right=target.getRight()+dp(16);
                int x=tabScroll.getScrollX(),w=tabScroll.getWidth();
                if(left<x)tabScroll.smoothScrollTo(Math.max(0,left),0);
                else if(right>x+w)tabScroll.smoothScrollTo(right-w,0);
            });
        }
    }

    private void refreshTab(TerminalSession window){
        Tab tab=tabs.get(window);
        if(tab!=null)tab.refresh(window==shownCurrent);
    }

    private final class Tab extends LinearLayout {
        private final TerminalSession window;
        final StatusDot dot;
        private final TextView text;
        private final Paint underline=new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean current;

        Tab(Context c,TerminalSession window,String label,boolean current){
            super(c);this.window=window;
            setGravity(Gravity.CENTER_VERTICAL);setBaselineAligned(false);setWillNotDraw(false);
            setPadding(dp(10),0,dp(10),0);
            setBackground(LumaUi.rippleSurface(Color.TRANSPARENT,0x14ffffff,dp(8),0,0));
            dot=new StatusDot(c);
            dot.setCompact(true);
            dot.setActivityActive(activityActive);
            LinearLayout.LayoutParams dotLp=new LinearLayout.LayoutParams(-2,-2);
            dotLp.rightMargin=dp(4);
            addView(dot,dotLp);
            text=new TextView(c);text.setText(label);text.setSingleLine(true);text.setIncludeFontPadding(false);
            text.setEllipsize(TextUtils.TruncateAt.END);text.setMaxWidth(dp(132));text.setTextSize(12.5f);
            addView(text,new LinearLayout.LayoutParams(-2,-2));
            underline.setColor(LumaUi.ACCENT);
            setContentDescription(label);
            setOnClickListener(v->{
                if(actions==null)return;
                if(window==shownCurrent)actions.reselect(window);else actions.select(window);
            });
            setOnLongClickListener(v->{
                if(actions==null)return false;
                LumaHapticsPrefs.performIfEnabled(v,HapticFeedbackConstants.LONG_PRESS);
                actions.manage(window);return true;
            });
            refresh(current);
        }

        void refresh(boolean isCurrent){
            current=isCurrent;
            boolean running=window.isRunning();
            dot.setActivityActive(activityActive);
            dot.showSession(window,window.getProgramStatusKind(),window.getProgramStatusMessage());
            text.setTypeface(isCurrent?LumaUi.MEDIUM:Typeface.DEFAULT);
            text.setTextColor(isCurrent?LumaUi.TEXT_PRIMARY:running?LumaUi.TEXT_MUTED:0x80898781);
            invalidate();
        }

        @Override protected void dispatchDraw(Canvas canvas){
            super.dispatchDraw(canvas);
            if(!current)return;
            float h=dp(2),w=Math.max(dp(12),text.getWidth()*0.6f);
            float cx=text.getLeft()+text.getWidth()/2f,y=Math.min(getHeight()-h,text.getBottom()+dp(3.5f));
            canvas.drawRoundRect(cx-w/2f,y,cx+w/2f,y+h,h/2f,h/2f,underline);
        }
    }

    private int dp(float n){return LumaUi.dp(getContext(),n);}
    private ImageButton button(ToolbarIcon icon){
        ImageButton button=new ImageButton(getContext());button.setImageDrawable(icon);button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int padH=dp(8),padV=dp(5.5f);button.setPadding(padH,padV,padH,padV);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(dp(35),dp(30));lp.gravity=Gravity.CENTER_VERTICAL;button.setLayoutParams(lp);
        button.setBackground(LumaUi.rippleSurface(Color.TRANSPARENT,0x14ffffff,dp(8),0,0));return button;
    }
}
