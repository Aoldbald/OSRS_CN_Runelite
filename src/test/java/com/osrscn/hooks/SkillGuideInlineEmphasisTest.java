package com.osrscn.hooks;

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

/** Group 860 prose reflow: white emphasis inside a paragraph stays part of the sentence; real headers do not. */
public class SkillGuideInlineEmphasisTest
{
    private static final int BODY = 0xff981f;
    private static final int WHITE = 0xffffff;

    // Magic overview, live client 2026-12: "auto-casting combat spells" is white mid-sentence.
    private static final String SENTENCE_EN = "Equipping a staff also enables auto-casting combat spells so you don't need to keep clicking it in the spellbook.";
    private static final String SENTENCE_ZH = "装备法杖还能启用自动施放战斗法术，这样你就不必一直在法术书里点击它。";
    private static final String HEADER_EN = "Getting Started";
    private static final String HEADER_ZH = "开始上手";
    private static final String NEXT_EN = "To get started, obtain some runes.";
    private static final String NEXT_ZH = "要开始，请获取一些符石。";
    // Hitpoints overview, live client 2026-12-09: white "in combat" is followed by a body slot starting ", simply".
    private static final String COMMA_EN = "To restore Hitpoints in combat, simply eat food.";
    private static final String COMMA_ZH = "要在战斗中恢复生命值，只需吃食物。";
    // Smithing, live client 2026-12-09: the table row was collected under the old always-space join.
    private static final String OLD_SPACED_EN = "Hammers can be bought from General Stores .";
    private static final String OLD_SPACED_ZH = "锤子可以在杂货店买到。";

    @Test public void whiteWordsMidParagraphTranslateWithTheSentenceAndRealHeaderStaysSeparate() throws Exception
    {
        Page p = new Page();
        // row 0: body + white on the same row; row 1: white then body on the same row
        p.row(4, new String[] {"Equipping", "a", "staff", "also", "enables"}, BODY, new String[] {"auto-casting", "combat"}, WHITE);
        p.row(20, new String[] {"spells"}, WHITE, new String[] {"so", "you", "don't", "need", "to", "keep"}, BODY);
        p.row(36, new String[] {"clicking", "it", "in", "the", "spellbook."}, BODY, null, 0);
        p.row(70, new String[] {"Getting", "Started"}, WHITE, null, 0);
        p.row(100, new String[] {"To", "get", "started,", "obtain", "some", "runes."}, BODY, null, 0);
        p.build();
        p.ticks(4);

        assertNotNull("page must commit: every run is in the tables", p.field("committedSig"));
        String all = p.allText();
        assertTrue(all, all.contains("装备法杖还能启用自动施放战斗法术"));
        assertTrue(all, all.contains(HEADER_ZH));
        assertTrue(all, all.contains("要开始"));
        assertFalse(all, all.contains("auto-casting"));
    }

    @Test public void whiteRowOnItsOwnBetweenParagraphsIsStillAHeader() throws Exception
    {
        Page p = new Page();
        p.row(4, new String[] {"Equipping", "a", "staff", "also", "enables", "auto-casting", "combat"}, BODY, null, 0);
        p.row(20, new String[] {"spells", "so", "you", "don't", "need", "to", "keep"}, BODY, null, 0);
        p.row(36, new String[] {"clicking", "it", "in", "the", "spellbook."}, BODY, null, 0);
        p.row(70, new String[] {"Getting", "Started"}, WHITE, null, 0);
        p.row(100, new String[] {"To", "get", "started,", "obtain", "some", "runes."}, BODY, null, 0);
        p.build();
        p.ticks(4);

        assertNotNull(p.field("committedSig"));
        String all = p.allText();
        assertTrue(all, all.contains("«" + HEADER_ZH + "»"));   // header laid as its own item
        assertTrue(all, all.contains("要开始"));
    }

    @Test public void bodySlotStartingWithPunctuationAfterWhiteJoinsWithoutASpace() throws Exception
    {
        Page p = new Page();
        p.row(4, new String[] {"To", "restore", "Hitpoints"}, BODY, new String[] {"in", "combat"}, WHITE);
        p.row(20, new String[] {", simply", "eat", "food."}, BODY, null, 0);
        p.build();
        p.ticks(4);

        assertNotNull("\"combat , simply\" must look up as \"combat, simply\"", p.field("committedSig"));
        String all = p.allText();
        assertTrue(all, all.replaceAll("[«»|]", "").contains(COMMA_ZH)); // laid across two lines
    }

    @Test public void rowStoredUnderTheOldSpacedJoinStillMatches() throws Exception
    {
        Page p = new Page();
        p.row(4, new String[] {"Hammers", "can", "be", "bought", "from"}, BODY, new String[] {"General", "Stores"}, WHITE);
        p.row(20, new String[] {"."}, BODY, null, 0);
        p.build();
        p.ticks(4);

        assertNotNull("old \"General Stores .\" row must still be found", p.field("committedSig"));
        assertTrue(p.allText(), p.allText().replaceAll("[«»|]", "").contains(OLD_SPACED_ZH));
    }

    @Test public void untranslatedRunWithWhiteEmphasisFallsBackInOneBodyColour() throws Exception
    {
        Page p = new Page();
        p.row(4, new String[] {"Nothing", "here", "is"}, BODY, new String[] {"in", "tables"}, WHITE);
        p.row(20, new String[] {"at", "all."}, BODY, null, 0);
        p.build();
        p.ticks(4);

        assertNotNull("English fallback must commit the page", p.field("committedSig"));
        for (Widget w : p.words)
        {
            String t = w.getText();
            if (t != null && !t.isEmpty())
            {
                // native ASCII takes the slot colour unless tagged: a white slot drew half the paragraph white
                assertTrue(t, t.startsWith("<col=ff981f>"));
            }
        }
    }

    private static final class Page
    {
        final InterfaceTranslator handler = new InterfaceTranslator();
        final List<Widget> words = new ArrayList<>();
        final Map<Widget, Map<String, Object>> props = new HashMap<>();
        final Widget container;

        Page() throws Exception
        {
            container = fake(0x0e | (860 << 16), -1, 0, null, WHITE);
            TranslationStore store = new TranslationStore();
            @SuppressWarnings("unchecked")
            Map<TranslationStore.Category, Map<String, String>> maps =
                    (Map<TranslationStore.Category, Map<String, String>>) get(store, "maps");
            Map<String, String> sg = maps.get(TranslationStore.Category.SKILL_GUIDE);
            sg.put(TranslationStore.normalize(SENTENCE_EN), SENTENCE_ZH);
            sg.put(TranslationStore.normalize(HEADER_EN), HEADER_ZH);
            sg.put(TranslationStore.normalize(NEXT_EN), NEXT_ZH);
            sg.put(TranslationStore.normalize(COMMA_EN), COMMA_ZH);
            sg.put(TranslationStore.normalize(OLD_SPACED_EN), OLD_SPACED_ZH);
            Translator real = new Translator();
            inject(real, "client", Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
                    (pr, m, a) -> m.getName().equals("getPlayers") ? java.util.Collections.emptyList() : dflt(m.getReturnType())));
            inject(real, "store", store);
            inject(real, "missing", new com.osrscn.translate.MissingCollector()
            {
                @Override public void record(String english, String category, String subCategory, String source) { }
            });
            inject(handler, "translator", real);
            inject(handler, "glyph", new GlyphService()
            {
                @Override public int uiSize() { return 14; }
                @Override public int glyphWidth(int size) { return 12; }
                @Override public int glyphHeight(int size) { return 14; }
                @Override public String toImgTags(String text, int color, int maxChars, int size) { return "«" + text + "»"; }
            });
            inject(handler, "client", Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
                    (pr, m, a) -> dflt(m.getReturnType())));
            inject(handler, "cfgAiInterface", false);
        }

        /** One native row: first group then an optional second group continuing on the same row. */
        void row(int y, String[] g1, int c1, String[] g2, int c2)
        {
            int x = 4;
            for (String[] g : new String[][] {g1, g2})
            {
                if (g == null) continue;
                int color = g == g1 ? c1 : c2;
                for (String t : g)
                {
                    Widget w = fake(0x0e | (860 << 16), words.size(), 4, t, color);
                    set(w, "OriginalX", x);
                    set(w, "OriginalY", y);
                    set(w, "Width", 30);
                    set(w, "OriginalWidth", 30);
                    set(w, "Height", 14);
                    words.add(w);
                    x += 34;
                }
            }
        }

        void build()
        {
            set(container, "Children", words.toArray(new Widget[0]));
            set(container, "Width", 300);
            for (Widget w : words) set(w, "Parent", container);
        }

        void ticks(int n) throws Exception
        {
            Method m = InterfaceTranslator.class.getDeclaredMethod("reflowProse", Widget.class, List.class);
            m.setAccessible(true);
            for (int i = 0; i < n; i++) m.invoke(handler, container, new ArrayList<>(words));
        }

        Object field(String name) throws Exception { return get(handler, name); }

        String allText()
        {
            StringBuilder sb = new StringBuilder();
            for (Widget w : words) sb.append(String.valueOf(w.getText()).replaceAll("</?col[^>]*>", "")).append('|');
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
        Field f = target.getClass().getDeclaredField(name);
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
