package com.osrscn.translate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.osrscn.text.Tags;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import org.junit.Test;

/**
 * Quest journal / overview text carries named style tokens (@qj_highlight@ ...) instead of colour tags since
 * game rev 242/243. Strings below are copied from missing_kvl7ug.tsv and the public tables.
 */
public class TranslatorStyleTokenTest
{
	private final RecordingCollector collected = new RecordingCollector();
	private final List<String> aiRequests = new ArrayList<>();
	private final Translator translator = new Translator();

	public TranslatorStyleTokenTest() throws Exception
	{
		set(translator, "client", client());
		set(translator, "store", new TranslationStore());
		set(translator, "missing", collected);
		set(translator, "ai", new AiTranslator()
		{
			@Override public synchronized String cached(String text) { return null; }

			@Override public String translate(String text, boolean persist)
			{
				aiRequests.add(text);
				return null;
			}
		});
		set(translator, "glyph", new com.osrscn.glyph.GlyphService()
		{
			@Override public String toImgTags(String text, int color, int maxChars, int size) { return text; }
		});
	}

	@Test
	public void overviewLineWithColourTemplateRowHits() throws Exception
	{
		ui("I can start this quest by talking to <colNum0>Willow<colNum1> on the path south of <colNum2>Ice Mountain<colNum3>.",
				"我可以与<colNum2>冰山<colNum3>南侧小径上的<colNum0>威洛<colNum1>交谈来开始此任务。");
		String out = render("I can start this quest by talking to @qj_highlight@Willow@qj_normal@ on the path south of "
				+ "@qj_highlight@Ice Mountain@qj_normal@.");
		assertEquals("我可以与<col=800000>冰山<col=000080>南侧小径上的<col=800000>威洛<col=000080>交谈来开始此任务。", out);
	}

	@Test
	public void plainRowForAMultiColourLineIsUsedAndTheColouredKeyIsCollected() throws Exception
	{
		ui("I can start this quest by drinking from a strange bottle on Dognose Island.",
				"我可以通过在狗鼻岛上饮用一个奇怪的瓶子来开始这个任务。");
		String out = render("I can start this quest by drinking from a @qj_highlight@strange bottle on Dognose Island"
				+ "@qj_normal@.", true);
		assertEquals("我可以通过在狗鼻岛上饮用一个奇怪的瓶子来开始这个任务。", Tags.stripTags(out));
		assertTrue(collected.keys.toString(), collected.keys.contains(
				"I can start this quest by drinking from a <colNum0>strange bottle on Dognose Island<colNum1>."));
	}

	@Test
	public void legacyColourTagsStillHit() throws Exception
	{
		ui("I can start this quest by talking to <colNum0>Willow<colNum1> on the path south of <colNum2>Ice Mountain<colNum3>.",
				"我可以与<colNum2>冰山<colNum3>南侧小径上的<colNum0>威洛<colNum1>交谈来开始此任务。");
		assertEquals("我可以与<col=800000>冰山<col=000080>南侧小径上的<col=800000>威洛<col=000080>交谈来开始此任务。",
				render("I can start this quest by talking to <col=800000>Willow<col=000080> on the path south of "
						+ "<col=800000>Ice Mountain<col=000080>."));
	}

	@Test
	public void tokenNameLineMatchesColouredRow() throws Exception
	{
		ui("<colNum0>Defender of Varrock</col>", "<colNum0>维洛克守护者</col>");
		assertEquals("<col=800000>维洛克守护者</col>", render("@qj_highlight@Defender of Varrock</col>"));
	}

	@Test
	public void plainRowMatchesTokenLine() throws Exception
	{
		ui("Defender of Varrock", "维洛克守护者");
		assertEquals("<col=800000>维洛克守护者</col><br>", render("@qj_highlight@Defender of Varrock<br>"));
	}

	@Test
	public void requirementLineWithTokenUsesPlainRow() throws Exception
	{
		ui("Level 20 Fletching", "制箭等级 20");
		String out = render("@qj_highlight@Level 20 Fletching<br>");
		assertEquals("<col=800000>制箭等级 20</col><br>", out);
		assertEquals(out, render("<col=800000>Level 20 Fletching<br>"));
	}

	@Test
	public void journalSentenceRowsHit() throws Exception
	{
		supp("I should see what else I can find with the help of the key.", "我应该看看借助这把钥匙还能找到什么。");
		supp("QUEST COMPLETE!", "任务完成！");
		assertEquals("我应该看看借助这把钥匙还能找到什么。", translator.translateJournalSentence(
				"I should see what else I can find with the help of the key.", false));
		assertEquals("任务完成！", translator.translateJournalSentence("QUEST COMPLETE!", false));
	}

	@Test
	public void expandTokensMapsKnownAndKeepsUnknown()
	{
		assertEquals("<col=800000>A<col=000080>B<col=ff0000>C", Tags.expandTokens("@qj_highlight@A@qj_normal@B@qj_done@C"));
		assertEquals("</col>x", Tags.expandTokens("@mes_normal@x"));
		assertEquals("mail me @home@ now", Tags.expandTokens("mail me @home@ now"));
		assertEquals("a@b", Tags.expandTokens("a@b"));
		assertNull(Tags.expandTokens(null));
	}

	@Test
	public void tokensBecomeColourPlaceholders()
	{
		assertEquals("talk to <colNum0>Willow<colNum1> now",
				Tags.placeholdColors("talk to @qj_highlight@Willow@qj_normal@ now"));
		assertEquals(java.util.Arrays.asList("<col=800000>", "<col=000080>"),
				Tags.colorTags("@qj_highlight@Willow@qj_normal@"));
		assertEquals("Willow", Tags.stripTags("@qj_highlight@Willow@qj_normal@"));
	}

	@Test
	public void collectorKeysUseThePlaceholderForm()
	{
		assertEquals("<colNum0>QUEST COMPLETE!", Tags.placeholdColors("@qj_done@QUEST COMPLETE!"));
	}

	private String render(String text) throws Exception
	{
		return render(text, false);
	}

	private String render(String text, boolean aiFallback) throws Exception
	{
		collected.keys.clear();
		Translator.Rendered r = translator.renderUi(text, 0xFFFFFF, 0, 14, aiFallback);
		return r == null ? null : r.text;
	}

	private void name(String en, String zh) throws Exception
	{
		table(TranslationStore.Category.NAME, en, zh);
	}

	private void ui(String en, String zh) throws Exception
	{
		table(TranslationStore.Category.INTERFACE, en, zh);
	}

	private void supp(String en, String zh) throws Exception
	{
		table(TranslationStore.Category.SUPPLEMENT, en, zh);
	}

	@SuppressWarnings("unchecked")
	private void table(TranslationStore.Category category, String key, String value) throws Exception
	{
		Field storeField = Translator.class.getDeclaredField("store");
		storeField.setAccessible(true);
		TranslationStore store = (TranslationStore) storeField.get(translator);
		Field mapsField = TranslationStore.class.getDeclaredField("maps");
		mapsField.setAccessible(true);
		Map<TranslationStore.Category, Map<String, String>> maps =
				(Map<TranslationStore.Category, Map<String, String>>) mapsField.get(store);
		maps.get(category).put(TranslationStore.normalize(key), value);
		// the case-insensitive index is built when the real TSVs load; tests seed it alongside the map
		Field lowerField = TranslationStore.class.getDeclaredField("lowerMaps");
		lowerField.setAccessible(true);
		Map<TranslationStore.Category, Map<String, String>> lowerMaps =
				(Map<TranslationStore.Category, Map<String, String>>) lowerField.get(store);
		Map<String, String> lower = lowerMaps.get(category);
		if (lower != null)
		{
			lower.put(TranslationStore.normalize(key).toLowerCase(), value);
		}
	}

	private static final class RecordingCollector extends MissingCollector
	{
		final List<String> keys = new ArrayList<>();

		@Override
		public void record(String english, String category, String subCategory, String source)
		{
			keys.add(english);
		}
	}

	private static void set(Object target, String name, Object value) throws Exception
	{
		Class<?> type = target.getClass();
		Field field;
		while (true)
		{
			try
			{
				field = type.getDeclaredField(name);
				break;
			}
			catch (NoSuchFieldException e)
			{
				type = type.getSuperclass();
				if (type == null) throw e;
			}
		}
		field.setAccessible(true);
		field.set(target, value);
	}

	private static Client client()
	{
		return (Client) Proxy.newProxyInstance(TranslatorStyleTokenTest.class.getClassLoader(),
				new Class<?>[] {Client.class}, (proxy, method, args) ->
				{
					switch (method.getName())
					{
						case "getTickCount": return 1;
						case "getPlayers": return Collections.emptyList();
						case "getLocalPlayer": return null;
						case "getGameState": return null;
						default: throw new AssertionError("Unexpected client call: " + method.getName());
					}
				});
	}
}
