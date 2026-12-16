package com.termux.terminal;

import java.util.*;
import java.util.regex.*;

/** Standard OSC 8 links only. Visible text, colors and filenames never create a link. */
public final class TerminalLinks {
    private static final Pattern SCHEME=Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):");
    private TerminalLinks(){}
    public static boolean isSystemUri(String value){
        if(value==null)return false;Matcher m=SCHEME.matcher(value);if(!m.find())return false;
        String scheme=m.group(1).toLowerCase(Locale.ROOT);
        if(Arrays.asList("file","javascript","data","intent","about","content","android-app","package","blob","vbscript").contains(scheme))return false;
        return value.substring(m.end()).startsWith("//")||Arrays.asList("mailto","tel","sms","smsto","geo","market").contains(scheme);
    }
    /** Validate a supplied OSC 8 destination; never search terminal text for one. */
    public static boolean isOpenable(String value){
        if(value==null||value.isEmpty())return false;
        if(value.matches("(?is)^(?:javascript|data|intent|about|content|android-app|package|blob|vbscript):.*"))return false;
        String stripped=TerminalFileTypes.stripLocationSuffix(value);
        Matcher scheme=SCHEME.matcher(stripped);
        if(scheme.find())return scheme.group(1).equalsIgnoreCase("file")||isSystemUri(value);
        if(TerminalFileTypes.isKnownFileTarget(value))return true;
        return value.startsWith("/")||value.startsWith("~/")||value.startsWith("./")||value.startsWith("../")||value.indexOf('/')>0;
    }
}
