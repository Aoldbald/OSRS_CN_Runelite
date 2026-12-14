package com.osrscn.hooks;

import com.osrscn.OsrscnConfig;
import com.osrscn.glyph.GlyphService;
import com.osrscn.translate.TranslationStore;
import com.osrscn.translate.Translator;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.widgets.Widget;
import org.junit.Test;
import static org.junit.Assert.*;

/** Group 860 prose reflow: a run no table/AI can translate must not hold the whole page in English. */
public class SkillGuideFallbackTest
{
    // Real rows from transcript_zh_supplement.tsv (lines 1540 and 1369).
    private static final String KNOWN_EN = "To get started, attack some enemies! Cows and Goblins east of Lumbridge are a good place to start.";
    private static final String KNOWN_ZH = "开始时，攻击一些敌人！仑桥镇东边的牛和哥布林是好的起点。";
    private static final String OLD_SPLIT_EN = "Combat Options panel then attack some enemies! Cows and Goblins east of Lumbridge are a good place to start. Certain weapons can be purchased from various shops around Gielinor, such as the";
    private static final String OLD_SPLIT_ZH = "战斗选项面板，然后攻击一些敌人！仑桥镇东边的牛和哥布林是开始的好地方。某些武器可以从基利诺尔各地的商店购买，比如";
    // The run the live Attack page produced after the game changed its text boundaries: in no table.
    private static final String MISSING_EN = "then attack some enemies! Cows and Goblins east of Lumbridge are a good place to start.";
    private static final String MISSING_ZH = "然后攻击一些敌人！仑桥镇东边的牛和哥布林是不错的起点。";

    @Test public void missingRunWithAiOffIsShownInEnglishAndTheRestInChinese() throws Exception
    {
        Page p = new Page(false);
        p.ticks(4);
        assertNotNull("page must commit instead of waiting forever", p.field("committedSig"));
        String all = p.allText();
        assertTrue(all, all.contains("仑桥镇"));                       // known paragraph translated
        assertTrue(all, p.laidEnglish().contains("Lumbridge"));       // missing paragraph: English glyph text
        assertTrue(all, p.laidEnglish().contains("enemies!"));
        assertEquals(1, count(all, "仑桥镇"));                         // and only the known one is Chinese
    }

    @Test public void aiOnKeepsWaitingForTheCapThenFallsBackAndLaterAiResultReplacesIt() throws Exception
    {
        Page p = new Page(true);
        p.ticks(150); // ~3s of 20ms ticks: still inside the wait, nothing laid, page stays English
        assertNull(p.field("committedSig"));
        assertEquals(p.originalJoined, p.allText());

        p.ticks(250); // past 8 incomplete passes (30-tick cooldown each): fallback
        assertNotNull("capped wait must lay the page out", p.field("committedSig"));
        assertTrue(p.allText().contains("仑桥镇"));
        assertTrue(p.laidEnglish().contains("Lumbridge"));
        assertEquals(1, count(p.allText(), "仑桥镇"));

        p.aiAnswer = MISSING_ZH; // the AI finally answers; the slow re-lay must pick it up
        p.ticks(300);
        assertEquals(2, count(p.allText(), "仑桥镇"));
        assertEquals("", p.laidEnglish());
        assertEquals(0, ((Integer) p.field("fallbackRetry")).intValue()); // fully translated: relay stops
    }

    @Test public void aiOnButBackendUnreachableFallsBackAtOnce() throws Exception
    {
        Page p = new Page(true);
        p.aiDown = true; // e.g. Ollama not running: no answer will ever arrive, so do not wait
        p.ticks(4);
        assertNotNull("page must commit without the AI wait", p.field("committedSig"));
        assertTrue(p.allText().contains("仑桥镇"));
        assertTrue(p.laidEnglish().contains("Lumbridge"));
    }

    @Test public void aRunThatAlreadyWaitedOutFallsBackAtOnceInANewFrame() throws Exception
    {
        Page p = new Page(true);
        p.ticks(400); // capped wait passed once
        assertNotNull(p.field("committedSig"));
        p.setField("capSig", null);
        p.setField("committedSig", null); // a new frame (e.g. scrolled) re-lays the same runs
        p.ticks(4);
        assertNotNull("known waited-out run must not wait again", p.field("committedSig"));
        assertTrue(p.laidEnglish().contains("Lumbridge"));
    }

    @Test public void glyphUploadPendingStillRetriesEveryTickAndNeverFallsBackToEnglishEarly() throws Exception
    {
        Page p = new Page(false);
        p.glyphReady = false; // toImgTags null: uploading
        p.ticks(10);
        assertNull(p.field("committedSig"));
        assertEquals(p.originalJoined, p.allText());
        p.glyphReady = true;
        p.ticks(2);
        assertNotNull(p.field("committedSig"));
        assertTrue(p.allText().contains("仑桥镇"));
    }

    private static int count(String s, String sub)
    {
        int n = 0;
        for (int i = s.indexOf(sub); i >= 0; i = s.indexOf(sub, i + 1)) n++;
        return n;
    }

    private static final class Page
    {
        final InterfaceTranslator handler = new InterfaceTranslator();
        final List<Widget> words = new ArrayList<>();
        final Map<Widget, Map<String, Object>> props = new HashMap<>();
        final Widget container;
        String originalJoined;
        volatile String aiAnswer;
        volatile boolean aiDown;
        volatile boolean glyphReady = true;

        Page(boolean ai) throws Exception
        {
            container = fake(0x0e | (860 << 16), -1, 0, null, 0xffffff);
            List<Widget> kids = new ArrayList<>();
            int y = 4;
            for (String para : new String[] {KNOWN_EN, MISSING_EN})
            {
                String[] ws = para.split(" ");
                for (int i = 0; i < ws.length; i++)
                {
                    if (i > 0 && i % 8 == 0) y += 16;
                    Widget w = fake(0x0e | (860 << 16), kids.size(), 4, ws[i], 0xdcdcdc);
                    set(w, "OriginalX", 4 + (i % 8) * 34);
                    set(w, "OriginalY", y);
                    set(w, "Width", 30);
                    set(w, "OriginalWidth", 30);
                    set(w, "Height", 14);
                    kids.add(w);
                }
                y += 16 + 28; // paragraph gap > 20
            }
            words.addAll(kids);
            set(container, "Children", kids.toArray(new Widget[0]));
            set(container, "Width", 300);
            for (Widget w : words) set(w, "Parent", container);
            StringBuilder sb = new StringBuilder();
            for (Widget w : words) sb.append(w.getText()).append('|');
            originalJoined = sb.toString();

            TranslationStore store = new TranslationStore();
            @SuppressWarnings("unchecked")
            Map<TranslationStore.Category, Map<String, String>> maps =
                    (Map<TranslationStore.Category, Map<String, String>>) get(store, "maps");
            Map<String, String> sg = maps.get(TranslationStore.Category.SKILL_GUIDE);
            sg.put(TranslationStore.normalize(KNOWN_EN), KNOWN_ZH);
            sg.put(TranslationStore.normalize(OLD_SPLIT_EN), OLD_SPLIT_ZH);
            Translator real = new Translator();
            inject(real, "client", Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
                    (pr, m, a) -> m.getName().equals("getPlayers") ? java.util.Collections.emptyList() : dflt(m.getReturnType())));
            inject(real, "store", store);
            inject(real, "missing", new com.osrscn.translate.MissingCollector()
            {
                @Override public void record(String english, String category, String subCategory, String source) { }
            });
            inject(real, "ai", new com.osrscn.translate.AiTranslator()
            {
                @Override public synchronized String cached(String text) { return answer(text); }
                @Override public String translate(String text, boolean persist) { return answer(text); }
            });
            inject(handler, "translator", real);
            inject(handler, "aiTranslator", new com.osrscn.translate.AiTranslator()
            {
                @Override public boolean isFailing() { return aiDown; }
            });
            inject(handler, "glyph", new GlyphService()
            {
                @Override public int uiSize() { return 14; }
                @Override public int glyphWidth(int size) { return 12; }
                @Override public int glyphHeight(int size) { return 14; }
                @Override public String toImgTags(String text, int color, int maxChars, int size)
                {
                    return glyphReady ? "«" + text + "»" : null;
                }
            });
            inject(handler, "client", Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
                    (pr, m, a) -> dflt(m.getReturnType())));
            inject(handler, "cfgAiInterface", ai);
        }

        String answer(String text)
        {
            return aiAnswer != null && text.contains("then attack some enemies") ? aiAnswer : null;
        }

        void ticks(int n) throws Exception
        {
            Method m = InterfaceTranslator.class.getDeclaredMethod("reflowProse", Widget.class, List.class);
            m.setAccessible(true);
            for (int i = 0; i < n; i++) m.invoke(handler, container, new ArrayList<>(words));
        }

        Object field(String name) throws Exception { return get(handler, name); }
        void setField(String name, Object v) throws Exception { inject(handler, name, v); }

        String allText()
        {
            StringBuilder sb = new StringBuilder();
            for (Widget w : words) sb.append(String.valueOf(w.getText()).replaceAll("</?col[^>]*>", "")).append('|');
            return sb.toString();
        }

        /** Concatenated text of slots holding laid glyph output that is English (no CJK inside the «»). */
        String laidEnglish()
        {
            StringBuilder sb = new StringBuilder();
            for (Widget w : words)
            {
                String t = w.getText();
                if (t == null) continue;
                t = t.replaceAll("</?col[^>]*>", "");
                for (String part : t.split("<br>"))
                {
                    if (part.startsWith("«") && part.chars().noneMatch(c -> c >= 0x2E80)) sb.append(part);
                }
            }
            return sb.toString();
        }

        Widget fake(int id, int index, int type, String text, int color)
        {
            Map<String, Object> m = new HashMap<>();
            m.put("Type", type);
            m.put("Text", text);
            m.put("TextColor", color);
            Widget w = (Widget) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Widget.class},
                    (pr, me, a) -> {
                        String n = me.getName();
                        if (n.equals("getId")) return id;
                        if (n.equals("getIndex")) return index;
                        if (n.equals("getRelativeX")) return orZero(m.get("OriginalX"));
                        if (n.equals("getRelativeY")) return orZero(m.get("OriginalY"));
                        if (n.equals("getDynamicChildren")) return m.get("Children");
                        if (n.equals("hashCode")) return System.identityHashCode(pr);
                        if (n.equals("equals")) return pr == a[0];
                        if (n.equals("toString")) return "fake" + index;
                        if (n.startsWith("set") && a != null && a.length == 1) { m.put(n.substring(3), a[0]); return null; }
                        if (n.startsWith("get") || n.startsWith("is") || n.startsWith("has"))
                        {
                            Object v = m.get(n.substring(n.startsWith("is") ? 2 : 3));
                            return v != null ? v : dflt(me.getReturnType());
                        }
                        return dflt(me.getReturnType());
                    });
            props.put(w, m);
            return w;
        }

        void set(Widget w, String k, Object v) { props.get(w).put(k, v); }
        private static Object orZero(Object o) { return o == null ? 0 : o; }
    }

    private static Object get(Object target, String name) throws Exception
    {
        Class<?> c = target.getClass();
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void inject(Object target, String name, Object value) throws Exception
    {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object dflt(Class<?> type)
    {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == long.class) return 0L;
        if (type == double.class) return 0D;
        if (type == float.class) return 0F;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == void.class) return null;
        return 0;
    }
}
