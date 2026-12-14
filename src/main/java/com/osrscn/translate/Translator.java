package com.osrscn.translate;

import com.osrscn.glyph.GlyphService;
import com.osrscn.text.Tags;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.Player;

/**
 * Translation facade: lookup table first, AI fallback second, then render to char-image tags.
 * Returns {@code null} when no translation is available yet, and also when the table says this text
 * stays English (see {@link #keepEnglish}); either way the caller keeps the original text untouched.
 *
 * <p>Call on the client thread (reads the local player name).
 */
@Singleton
public class Translator
{
	private static final String PLAYER_NAME = "[player name]";
	private static final int CJK_MIN = 0x2E80; // same cut-off the glyph renderer uses for "needs a char-image"
	private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,]\\d+)*");
	private static final Pattern WORDY = Pattern.compile("[A-Za-z]{3,}"); // has a real word worth AI-translating
	private static final Pattern HAS_LETTER = Pattern.compile("[A-Za-z]");
	private static final Pattern TOP_THREE_WERE = Pattern.compile("(?i)(top three .+? were )(.+?)([.!?])");
	private static final Pattern TOP_CRAB_WAS = Pattern.compile("(?i)the top crab crusher was (.+?)([.!?])");
	private static final Pattern MEMBERS_LINE = Pattern.compile("(?i)^Members:\\s*(.+)$");
	// GE transaction lines are parameterized by item: one hard row per item would never end, so the
	// frame is composed here and the item goes through the name table (17k entries) instead.
	private static final Pattern GE_TRADE_LINE = Pattern.compile(
			"(?i)^Grand Exchange: Finished (buying|selling) (<Num\\d+>) x (.+)$");
	private static final Pattern GE_OFFER_LINE = Pattern.compile(
			"(?i)^(Buy|Sell): (<Num\\d+>) x (.+)$");
	// Offer labels in the exchange window: same deal, the item is the only variable part.
	private static final Pattern GE_DONE_LINE = Pattern.compile("(?i)^(Bought|Sold|Buying|Selling):\\s*(.+)$");
	// Quest list entry. Both halves are already in the tables (every quest name, and the three states),
	// so composing it covers all ~200 quests instead of one collected row per quest per state.
	private static final Pattern QUEST_STATE_LINE = Pattern.compile(
			"^Quest: (.+?) \\((Not Started|In Progress|Completed)\\)$");
	// Quest-complete scroll / chat congratulation: the quest name is the only variable and every
	// quest name is already in the tables, so compose these instead of one row per quest.
	private static final Pattern QUEST_DONE_LINE = Pattern.compile("^You have completed (.+?)!$");
	private static final Pattern QUEST_DONE_CHAT = Pattern.compile("(?i)^Congratulations, you've completed a quest:\\s*(.+)$");
	// Reward-scroll XP line ("3,875 Crafting XP"): the skill is the only variable part.
	private static final Pattern SKILL_XP_LINE = Pattern.compile("^(<Num\\d+>) ([A-Za-z]+) XP$");
	// Level-up chat lines arrive as "<skillId>|Check the skill guide ...": the engine reads the
	// prefix to make "skill guide" clickable, so it must survive translation untouched.
	private static final Pattern CHAT_LINK_PREFIX = Pattern.compile("^(\\d{1,3}\\|)(.+)$", Pattern.DOTALL);
	private static final Pattern GUEST_CLAN_REQUEST = Pattern.compile(
			"^(<col=[0-9a-fA-F]{1,6}>)?Requesting access to chat as guest of (.+?)\\.\\.\\.(</col>)?$");
	private static final Pattern WHOLE_CHAT_COLOR = Pattern.compile("^<col=[0-9a-fA-F]{1,6}>");
	// Combat-achievement "Monster: <name>" line: the prefix is fixed and the name lives in the name
	// table (incl. bosses), so compose "怪物：" + looked-up name instead of needing a whole-line entry.
	private static final Pattern MONSTER_LINE = Pattern.compile("(?i)^Monster:\\s*(.+)$");
	// Combat-achievement boss page title ("Combat Achievements - <boss>"). The transcript data only ever
	// carried the ~67 old bosses as whole rows; every newer boss page missed locally and fell through to
	// the AI. Same scheme as Monster: above - the fixed prefix plus the boss name from the name table
	// composes all of them, including bosses shipped after this build.
	private static final Pattern CA_TITLE_LINE = Pattern.compile("^Combat Achievements - (.+)$");
	private static final Pattern REQUIRES_LINE = Pattern.compile("(?i)^Requires:\\s*(.+)$");
	// Examine "Price of <item>: GE average <Num0> HA value <Num1>" - the item lives in the name table, so
	// compose a consistent line from the looked-up name instead of needing a whole-line entry per item.
	private static final Pattern PRICE_LINE = Pattern.compile("(?i)^Price of (.+?):\\s*(.+)$");
	private static final Pattern PRICE_QTY = Pattern.compile("(?i)^(<Num\\d+>)\\s*x\\s*(.+)$");
	private static final Pattern GE_AVERAGE = Pattern.compile("(?i)GE average\\s*(<Num\\d+>)");
	private static final Pattern HA_VALUE = Pattern.compile("(?i)HA value\\s*(<Num\\d+>)");
	private static final Pattern PRICE_EACH = Pattern.compile("(?i)\\((<Num\\d+>)\\s*ea\\)");
	private static final Pattern LEVEL_REQUIREMENT = Pattern.compile(
			"(?i)^(<colNum\\d+>)?\\s*Level\\s+((?:<Num\\d+>)|\\d+(?:[.,]\\d+)*)\\s+(.+?)(</col>)?$");
	private static final Pattern PLAYER_NAME_CHARS = Pattern.compile("[A-Za-z0-9 _-]+");

	@Inject
	private Client client;
	@Inject
	private TranslationStore store;
	@Inject
	private AiTranslator ai;
	@Inject
	private GlyphService glyph;
	@Inject
	private MissingCollector missing;

	// Nearby-player names, compiled into one alternation and rebuilt at most once per game tick. Built
	// and read on the client thread only; published as an immutable snapshot so a stray read from
	// anywhere else still sees a matching tick/pattern pair.
	private volatile NearbyNames nearby = NearbyNames.EMPTY;

	/**
	 * @param english  plain English source text (tags already stripped by the caller)
	 * @param colorRgb colour to render the Chinese glyphs in
	 * @return rendered Chinese (char-image tags), or null if not translated yet
	 */
	public String translate(String english, int colorRgb, int maxChars)
	{
		String zh = plain(english);
		if (zh == null)
		{
			return null;
		}
		return render(zh, colorRgb, maxChars, glyph.uiSize());
	}

	/**
	 * True when a lookup result carries no CJK, i.e. the data deliberately keeps this text in English:
	 * fairy-ring dial letters ("A" -&gt; "A"), "PvP", ":-(", orc speech ("Kl-Kra!"), untranslated proper
	 * nouns. Such a row is a real table hit, never a miss - it must not reach the AI or the missing
	 * collector - but there is nothing for us to draw, so the surface is told "nothing to do" and leaves
	 * the text (and the native bitmap font that draws it best) alone.
	 *
	 * <p>Tested on the value rather than {@code zh.equals(en)} because the harm comes from taking a widget
	 * over, not from the two columns matching: near-identity rows ("Bosses" -&gt; "Boss") and accented-Latin
	 * flavour lines have nothing to render either. Anything with real Chinese in it fails this test and
	 * takes the normal path.
	 */
	private static boolean keepEnglish(String zh)
	{
		int i = 0;
		int len = zh.length();
		while (i < len)
		{
			int cp = zh.codePointAt(i);
			if (cp >= CJK_MIN)
			{
				return false;
			}
			i += Character.charCount(cp);
		}
		return true;
	}

	/** Render to char-image tags, or null when there is nothing to render (see {@link #keepEnglish}). */
	private String render(String zh, int colorRgb, int maxChars, int size)
	{
		return keepEnglish(zh) ? null : glyph.toImgTags(zh, colorRgb, maxChars, size);
	}

	/**
	 * Plain-text translation (lookup table then AI), without rendering to char-images. For Swing UI
	 * (the side panel) which draws with a real CJK font. Returns null if not translated yet.
	 */
	public String plain(String english)
	{
		return plainCore(english, null, null, null, false);
	}

	/**
	 * Like {@link #plain} but, on a table miss, records the line to {@link MissingCollector} tagged with
	 * the given transcript columns (category / NPC / speaker) so the collected file lines up with the data
	 * tables. Used by the dialogue handler, which knows the NPC and speaker.
	 */
	public String plainCollect(String english, String category, String subCategory, String source)
	{
		return plainCore(english, category, subCategory, source, true);
	}

	private String plainCore(String english, String category, String subCategory, String source, boolean collect)
	{
		return plainCore(english, category, subCategory, source, collect, hasIdentityContext(english));
	}

	/** Preserve a known identity frame before callers strip tags or split its text. */
	public static boolean hasIdentityContext(String text)
	{
		return MissingPrivacy.identityContext(text);
	}

	private String plainCore(String english, String category, String subCategory, String source, boolean collect, boolean identity)
	{
		if (english == null || english.trim().isEmpty())
		{
			return null;
		}
		String zh = tableHit(english);
		if (zh != null)
		{
			return keepEnglish(zh) ? null : zh;
		}
		// Rows keyed on a name placeholder ("[Fremennik name]") can never match exactly: the client only
		// knows the account name, not the second name the game hands the player. A tolerant hit backfills
		// the on-screen name and is final - recording or AI-translating it would leak that name off the
		// machine (missing.tsv / the AI disk cache).
		zh = store.lookupPlaceholderTolerant(english);
		if (zh != null)
		{
			return keepEnglish(zh) ? null : zh;
		}
		if (identity) return null;
		if (collect)
		{
			missing.record(collectKey(english), category, collectKey(subCategory), collectKey(source));
		}
		return aiTranslate(english, true);
	}

	/**
	 * Dialogue has a small, intentionally separate numeric-template consumer. Keep its exact and
	 * identity behaviour aligned with {@link #plainCore}; unlike UI/chat it must not inherit the
	 * broader price, synthetic, player-list, or cross-category fallback rules from templateLookup.
	 */
	private String plainDialogueCore(String english, String category, String subCategory, String source,
			boolean collect, boolean identity, boolean allowAiRequests)
	{
		if (english == null || english.trim().isEmpty())
		{
			return null;
		}
		String zh = tableHit(english);
		if (zh != null)
		{
			return keepEnglish(zh) ? null : zh;
		}
		zh = store.lookupPlaceholderTolerant(english);
		if (zh != null)
		{
			return keepEnglish(zh) ? null : zh;
		}
		if (identity)
		{
			return null;
		}
		zh = dialogueNumericTemplate(english);
		if (zh != null)
		{
			return keepEnglish(zh) ? null : zh;
		}
		if (collect)
		{
			missing.record(collectKey(english), category, collectKey(subCategory), collectKey(source));
		}
		return aiTranslate(english, true, true, allowAiRequests, null, false);
	}

	private String dialogueNumericTemplate(String english)
	{
		if (!HAS_LETTER.matcher(Tags.stripColorPlaceholders(english)).find())
		{
			return null;
		}
		List<String> nums = new ArrayList<>();
		String template = templatizeNumbers(english, nums);
		if (nums.isEmpty())
		{
			return null;
		}
		String zh = store.lookup(TranslationStore.Category.DIALOGUE, template);
		if (zh == null)
		{
			zh = store.lookup(TranslationStore.Category.DIALOGUE_EXPERIMENTAL, template);
		}
		if (zh == null)
		{
			return null;
		}
		for (int i = 0; i < nums.size(); i++)
		{
			zh = zh.replace("<Num" + i + ">", nums.get(i));
		}
		return zh;
	}

	/**
	 * Name-masked table hit for {@code english}, or null on a genuine miss. A hit is final either way:
	 * an English-only value means "checked, keep English", so it must not fall through to the collector
	 * or the AI (which would mistranslate it). The value is returned raw - the caller applies
	 * {@link #keepEnglish} itself, so it can tell "hit but nothing to draw" from a miss.
	 */
	private String tableHit(String english)
	{
		String name = playerName();
		if (name != null)
		{
			String zh = store.lookupAny(english.replace(name, PLAYER_NAME));
			if (zh != null)
			{
				return keepEnglish(zh) ? zh : zh.replace(PLAYER_NAME, name);
			}
		}
		return store.lookupAny(english);
	}

	/**
	 * Colour-aware dialogue translation. A line with an inline {@code <col=..>} segment (e.g. the red
	 * "Hardcore Group Ironmen" in a tutor line) keeps its colours by translating the {@code <colNumN>}
	 * templated form: coloured transcript entries are stored that way, and the AI is told to preserve
	 * tags, so the placeholders survive and {@link Tags#restoreColors} paints each segment. Safety: an
	 * uncoloured line takes the exact plain path unchanged; if the model drops or reorders the
	 * placeholders (count mismatch) we strip them and render single-colour, so a coloured line never
	 * comes out worse than today. Returns {@code null} while the AI is still in flight (caller retries).
	 */
	public String plainColored(String text, String category, String subCategory, String source)
	{
		return plainColored(text, category, subCategory, source, true, false, true);
	}

	/** Recolour an existing dialogue without collecting again or losing its original identity frame. */
	public String plainColoredNoCollect(String text)
	{
		return plainColored(text, null, null, null, false, false, true);
	}

	/** Colour-aware dialogue lookup with only exact and numeric-template table matching. */
	public String plainColoredDialogue(String text, String category, String subCategory, String source)
	{
		return plainColored(text, category, subCategory, source, true, true, true);
	}

	/** Re-render a known dialogue translation without collection or an AI request. */
	public String plainColoredDialogueNoCollect(String text)
	{
		return plainColored(text, null, null, null, false, true, false);
	}

	private String plainColored(String text, String category, String subCategory, String source, boolean collect,
			boolean dialogueOnly, boolean allowAi)
	{
		if (text == null || text.trim().isEmpty())
		{
			return null;
		}
		text = Tags.expandTokens(text);
		List<String> colors = Tags.colorTags(text);
		if (colors.isEmpty())
		{
			String plain = Tags.stripTags(text);
			return dialogueOnly
					? plainDialogueCore(plain, category, subCategory, source, collect, hasIdentityContext(text), allowAi)
					: plainCore(plain, category, subCategory, source, collect, hasIdentityContext(text));
		}
		// The tables often hold only the plain form of a coloured line, so a <colNumN> miss retries with
		// colours stripped before anything is recorded or sent to the AI; the placeholder-count check
		// below then renders such a hit single-colour, which still beats leaving the line English.
		String templated = Tags.placeholdColors(text);
		String zh = tableHit(templated);
		if (zh == null)
		{
			zh = tableHit(Tags.stripTags(text));
		}
		if (zh != null && keepEnglish(zh))
		{
			return null;
		}
		if (zh == null && dialogueOnly && !hasIdentityContext(text))
		{
			// Exact coloured and plain rows above retain their existing priority. For a template miss,
			// prefer the colour-carrying key, then the plain template as a safe single-colour fallback.
			zh = dialogueNumericTemplate(templated);
			if (zh == null)
			{
				zh = dialogueNumericTemplate(Tags.stripTags(text));
			}
		}
		if (zh == null)
		{
			zh = dialogueOnly
					? plainDialogueCore(templated, category, subCategory, source, collect, hasIdentityContext(text), allowAi)
					: plainCore(templated, category, subCategory, source, collect, hasIdentityContext(text));
			if (zh == null)
			{
				return null;
			}
		}
		if (Tags.placeholderCount(zh) == colors.size())
		{
			return Tags.restoreColors(zh, colors);
		}
		if (collect && category != null)
		{
			// Only a plain row (or a placeholder-dropping reply) matched, so the line loses its colours:
			// collect the coloured key so the data gains a row that keeps them.
			missing.record(colouredCollectKey(text), category, collectKey(subCategory), collectKey(source));
		}
		return Tags.stripColorPlaceholders(zh);
	}

	/**
	 * Plain-text translation with no client access (no player-name substitution), safe to call from
	 * the Swing thread - used by the side panel's manual translate box. English-only rows are returned
	 * verbatim rather than suppressed: the panel draws with a real font, so showing what the table holds
	 * is the useful answer there.
	 */
	public String plainNoPlayer(String english)
	{
		if (english == null || english.trim().isEmpty())
		{
			return null;
		}
		return lookupOrAi(english, false);
	}

	/** Lookup table then AI fallback for an already player-name-substituted query. */
	private String lookupOrAi(String query, boolean protectPlayerNames)
	{
		String zh = store.lookupAny(query);
		if (zh == null)
		{
			zh = aiTranslate(query, protectPlayerNames);
		}
		return zh;
	}

	/**
	 * Lookup-only translation for menus/interface: no AI fallback (must be instant, no flicker).
	 * Tries {@code category} then falls back to NAME for entity-style text.
	 *
	 * @param maxChars wrap with {@code <br>} after this many visual chars (0 = no wrap)
	 * @param size     glyph point size ({@link GlyphService#uiSize()} / {@link GlyphService#smallSize()})
	 * @return rendered Chinese (char-image tags), or null if not in the table / not ready yet
	 */
	public String lookupRender(TranslationStore.Category category, String english, int colorRgb, int maxChars, int size)
	{
		if (english == null || english.trim().isEmpty())
		{
			return null;
		}
		String zh = store.lookup(category, english);
		if (zh == null && category != TranslationStore.Category.NAME)
		{
			zh = store.lookup(TranslationStore.Category.NAME, english);
		}
		if (zh == null)
		{
			return null;
		}
		return render(zh, colorRgb, maxChars, size);
	}

	// Menu options: action verbs first, then item actions and interface / name labels.
	private static final TranslationStore.Category[] MENU_ORDER = {
			TranslationStore.Category.ACTIONS, TranslationStore.Category.INVENTORY_ACTIONS,
			TranslationStore.Category.INTERFACE, TranslationStore.Category.NAME,
	};

	/**
	 * Render a whole menu option that embeds a coloured entity, e.g. {@code "Open <col=ff9040>Ardougne
	 * Journal</col>"} whose transcript key stores the colour as {@code <colNum0>}. Colours are templated to
	 * {@code <colNumN>}, looked up, then restored, so the rendered Chinese keeps the entity's colour. This is
	 * what {@code lookupRender}'s plain (colour-stripped) lookup misses. Lookup only, no AI.
	 *
	 * @return rendered char-image tags, or null if not in the tables.
	 */
	public String lookupRenderMenuOption(String option, int colorRgb, int size)
	{
		if (option == null || option.trim().isEmpty())
		{
			return null;
		}
		List<String> colors = Tags.colorTags(option);
		String zh = templateLookup(Tags.placeholdColors(option), MENU_ORDER);
		if (zh == null)
		{
			missing.record(collectKey(option), "interface", "", "");
			return null;
		}
		// render() may still return null (English-only row): that is a hit, so nothing is collected here.
		return render(Tags.restoreColors(zh, colors), colorRgb, 0, size);
	}

	// Tables tried, in order, for generic interface text (LVL_UP covers level-up chat messages).
	private static final TranslationStore.Category[] UI_ORDER = {
			TranslationStore.Category.INTERFACE, TranslationStore.Category.SKILL_GUIDE,
			TranslationStore.Category.GAME_TEXT, TranslationStore.Category.LVL_UP,
			TranslationStore.Category.NAME, TranslationStore.Category.EXAMINE,
			TranslationStore.Category.SUPPLEMENT,
	};

	// Chat/game messages often come from dialogue captures even when shown in the chatbox.
	private static final TranslationStore.Category[] CHAT_ORDER = {
			TranslationStore.Category.DIALOGUE, TranslationStore.Category.GAME_TEXT,
			TranslationStore.Category.LVL_UP, TranslationStore.Category.INTERFACE,
			TranslationStore.Category.NAME, TranslationStore.Category.EXAMINE,
			TranslationStore.Category.SUPPLEMENT, TranslationStore.Category.DIALOGUE_EXPERIMENTAL,
	};

	/**
	 * Lookup-only render for interface widgets, trying several tables (interface labels, game text,
	 * names, examine, manual) so pages with mixed content (quests, spell info, ...) get covered.
	 * Numbers are templated to {@code <Num0>}, ... so a
	 * single table entry (e.g. {@code "Level <Num0><br>Sharp Eye<br>Increases ... <Num1>%."}) matches
	 * any concrete instance; the real numbers are substituted back into the translation. Colour tags
	 * are dropped first so their hex digits are not mistaken for numbers.
	 *
	 * @param aiFallback for descriptive boxes (spell/prayer/...), translate table-missing lines with
	 *                   the AI backend (async, cached). Off for general UI to avoid translating junk.
	 */
	public String lookupRenderUi(String text, int colorRgb, int maxChars, int size, boolean aiFallback)
	{
		Rendered r = renderUi(text, colorRgb, maxChars, size, aiFallback);
		return r == null ? null : r.text;
	}

	/** Result of {@link #renderUi}: the rendered text plus whether every translatable line is done. */
	public static final class Rendered
	{
		public final String text;
		public final boolean complete; // false if a real (wordy) line is still untranslated (AI pending)

		Rendered(String text, boolean complete)
		{
			this.text = text;
			this.complete = complete;
		}
	}

	/**
	 * Like {@link #lookupRenderUi} but also reports completeness. A multi-line info box whose AI lines
	 * are still pending renders partially and returns {@code complete == false}; the caller should keep
	 * re-translating it until complete, otherwise the box stays half-English forever (the partial would
	 * be cached and never upgraded once the AI results land).
	 */
	public Rendered renderUi(String text, int colorRgb, int maxChars, int size, boolean aiFallback)
	{
		return renderUi(text, colorRgb, maxChars, size, aiFallback, true);
	}

	/**
	 * @param persist whether AI translations of table-missing lines are written to the on-disk cache.
	 *                Player chat passes {@code false} (slang rarely recurs; keep it memory-only).
	 */
	public Rendered renderUi(String text, int colorRgb, int maxChars, int size, boolean aiFallback, boolean persist)
	{
		return renderWithOrder(text, colorRgb, maxChars, size, aiFallback, persist, UI_ORDER, "interface");
	}

	public Rendered renderChat(String text, int colorRgb, int maxChars, int size, boolean aiFallback, boolean persist)
	{
		return renderChat(text, colorRgb, maxChars, size, aiFallback, persist, true, null, false, null);
	}

	/** Game message with its type, so fixed system frames can be rendered locally. */
	public Rendered renderChat(String text, int colorRgb, int maxChars, int size, boolean aiFallback,
			boolean persist, net.runelite.api.ChatMessageType type)
	{
		return renderChat(text, colorRgb, maxChars, size, aiFallback, persist, true, null, false, type);
	}

	/** Repaint chat from tables and AI cache without requests, persistence or missing collection. */
	public Rendered renderChatCached(String text, int colorRgb, int maxChars, int size)
	{
		return renderChat(text, colorRgb, maxChars, size, true, false, false, null, false, null);
	}

	/** Repaint a game message with its original type, without requests or collection. */
	public Rendered renderChatCached(String text, int colorRgb, int maxChars, int size,
			net.runelite.api.ChatMessageType type)
	{
		return renderChat(text, colorRgb, maxChars, size, true, false, false, null, false, type);
	}

	/** Cached repaint for an independently authorized player message; never dispatches or persists. */
	public Rendered renderPlayerChatCached(String text, int colorRgb, int maxChars, int size)
	{
		return renderChat(text, colorRgb, maxChars, size, true, false, false, null, true, null);
	}

	/** Player-mode permit reaches each AI admission; table and cached rendering stay unchanged. */
	public Rendered renderChat(String text, int colorRgb, int maxChars, int size, boolean aiFallback,
			boolean persist, AiTranslator.RequestPermit permit)
	{
		return renderChat(text, colorRgb, maxChars, size, aiFallback, persist, true, permit, true, null);
	}

	private Rendered renderChat(String text, int colorRgb, int maxChars, int size, boolean aiFallback,
			boolean persist, boolean allowRequests, AiTranslator.RequestPermit permit, boolean playerChat,
			net.runelite.api.ChatMessageType messageType)
	{
		// Game messages pass persist=true and are safe to collect; player chat passes persist=false
		// and must never be written to missing.tsv.
		if (!playerChat && isChannelNoticeType(messageType))
		{
			String zh = localChannelNotice(text, messageType);
			// These system channels are local-only, including unknown frames and pending glyphs.
			if (zh == null) return null;
			String img = render(zh, colorRgb, maxChars, size);
			return img == null ? null : new Rendered(img, true);
		}
		if (!playerChat && messageType == net.runelite.api.ChatMessageType.SPAM && text != null)
		{
			String zh = guestClanRequest(text);
			if (zh != null)
			{
				String img = render(zh, colorRgb, maxChars, size);
				return img == null ? null : new Rendered(img, true);
			}
		}
		Matcher link = text == null ? null : CHAT_LINK_PREFIX.matcher(text);
		if (link != null && link.matches())
		{
			Rendered r = renderWithOrder(link.group(2), colorRgb, maxChars, size, aiFallback, persist,
					CHAT_ORDER, persist ? "gameText" : null, allowRequests, permit, playerChat);
			return r == null ? null : new Rendered(link.group(1) + r.text, r.complete);
		}
		return renderWithOrder(text, colorRgb, maxChars, size, aiFallback, persist, CHAT_ORDER, persist ? "gameText" : null, allowRequests, permit, playerChat);
	}

	private static String guestClanRequest(String text)
	{
		Matcher request = GUEST_CLAN_REQUEST.matcher(text);
		if (!request.matches()) return null;
		String name = request.group(2);
		if (!validLocalChatName(name)) return null;
		String open = request.group(1);
		String close = request.group(3);
		if ((open == null) != (close == null)) return null;
		String zh = "正在申请以访客身份进入 " + name + " 的公会聊天频道...";
		return open == null ? zh : open + zh + close;
	}

	private static boolean validLocalChatName(String name)
	{
		if (name.trim().isEmpty() || name.contains("...") || name.indexOf('<') >= 0 || name.indexOf('>') >= 0)
			return false;
		for (int i = 0; i < name.length(); i++)
		{
			char c = name.charAt(i);
			if (Character.isISOControl(c)) return false;
			if (Character.isHighSurrogate(c))
			{
				if (i + 1 >= name.length() || !Character.isLowSurrogate(name.charAt(++i))) return false;
			}
			else if (Character.isLowSurrogate(c)) return false;
		}
		return true;
	}

	private static boolean isChannelNoticeType(net.runelite.api.ChatMessageType type)
	{
		return type == net.runelite.api.ChatMessageType.FRIENDSCHATNOTIFICATION
				|| type == net.runelite.api.ChatMessageType.CLAN_MESSAGE
				|| type == net.runelite.api.ChatMessageType.CLAN_GUEST_MESSAGE;
	}

	/** Admit only known fixed system frames; never track arbitrary channel notifications. */
	public static boolean hasLocalChannelNotice(String text, net.runelite.api.ChatMessageType type)
	{
		return localChannelNotice(text, type) != null;
	}

	private static String localChannelNotice(String text, net.runelite.api.ChatMessageType type)
	{
		if (text == null || !isChannelNoticeType(type)) return null;
		String open = "";
		Matcher color = WHOLE_CHAT_COLOR.matcher(text);
		if (color.find())
		{
			if (!text.endsWith("</col>")) return null;
			open = color.group();
			text = text.substring(open.length(), text.length() - "</col>".length());
		}
		String zh = null;
		switch (type)
		{
			case FRIENDSCHATNOTIFICATION:
				if (text.equals("Attempting to join chat-channel...")) zh = "正在尝试加入聊天频道...";
				else if (text.equals("To talk, start each line of chat with the / symbol."))
					zh = "要发言，请在每条消息开头输入 /。";
				else if (text.startsWith("Now talking in chat-channel "))
				{
					String name = text.substring("Now talking in chat-channel ".length());
					if (validLocalChatName(name)) zh = "已进入聊天频道 " + name;
				}
				break;
			case CLAN_MESSAGE:
				if (text.equals("To talk in your clan's channel, start each line of chat with // or /c."))
					zh = "要在公会频道发言，请在每条消息开头输入 // 或 /c。";
				break;
			case CLAN_GUEST_MESSAGE:
				if (text.equals("Attempting to reconnect to guest channel automatically..."))
					zh = "正在尝试自动重新连接访客频道...";
				else if (text.equals("To talk, start each line of chat with /// or /gc."))
					zh = "要发言，请在每条消息开头输入 /// 或 /gc。";
				else if (text.startsWith("You are now a guest of "))
				{
					String help = "<br>To talk, start each line of chat with /// or /gc.";
					boolean joined = text.endsWith(help);
					String welcome = joined ? text.substring(0, text.length() - help.length()) : text;
					if (welcome.endsWith("."))
					{
						String name = welcome.substring("You are now a guest of ".length(), welcome.length() - 1);
						if (validLocalChatName(name)) zh = "你现在是 " + name + " 的访客。"
								+ (joined ? "<br>要发言，请在每条消息开头输入 /// 或 /gc。" : "");
					}
				}
				break;
			default: break;
		}
		return zh == null || open.isEmpty() ? zh : open + zh + "</col>";
	}

	/**
	 * Like {@link #renderUi} but never writes missing rows and keeps AI results memory-only - for
	 * surfaces whose text is player-controlled (boat names, hiscores) or mid-reflow (reconstruct
	 * groups while the reflow toggle is off).
	 */
	public Rendered renderUiNoCollect(String text, int colorRgb, int maxChars, int size, boolean aiFallback)
	{
		return renderWithOrder(text, colorRgb, maxChars, size, aiFallback, false, UI_ORDER, null);
	}

	private Rendered renderWithOrder(String text, int colorRgb, int maxChars, int size, boolean aiFallback, boolean persist,
			TranslationStore.Category[] order, String collectSource)
	{
		return renderWithOrder(text, colorRgb, maxChars, size, aiFallback, persist, order, collectSource, true, null, false);
	}

	private Rendered renderWithOrder(String text, int colorRgb, int maxChars, int size, boolean aiFallback, boolean persist,
			TranslationStore.Category[] order, String collectSource, boolean allowRequests, AiTranslator.RequestPermit permit, boolean playerChat)
	{
		if (text == null || text.trim().isEmpty())
		{
			return null;
		}
		if (!playerChat)
		{
			text = Tags.expandTokens(text);
		}
		// Preserve the identity frame before per-line collection can detach its sensitive tail.
		boolean identity = hasIdentityContext(text);
		if (identity) collectSource = null;
		// Colours are looked up as <colNumN> placeholders (the data stores them that way) and restored to
		// real <col=..> tags afterwards, so the colour-aware glyph renderer can colour each segment.
		// First try the whole widget as one entry (multi-line info boxes like prayer/spell are combined).
		List<String> wholeColors = Tags.colorTags(text);
		String whole = lookupPeriodTolerant(Tags.placeholdColors(text), order);
		if (whole != null)
		{
			// A hit ends the walk even when render() declines it (English-only row): no per-line retry, no
			// collected row, no AI - the caller just keeps the text the client already drew.
			String img = render(Tags.restoreColors(whole, wholeColors), colorRgb, maxChars, size);
			return img == null ? null : new Rendered(img, true);
		}
		// A detached name may also match an ordinary table word. Keep the complete frame on a miss.
		if (identity && !playerChat) return null;
		if (text.contains("<br>") || text.contains("<u") || text.contains("<str") || aiFallback)
		{
			// per-line: some widgets pack independent labels (e.g. chat tab "Game<br>On"); also lets the
			// AI fill individual lines a combined entry doesn't cover. Each line is placeheld/restored on
			// its own so colour indices match the data (which stores each entry from <colNum0>).
			String[] lines = text.split("<br>", -1);
			StringBuilder sb = new StringBuilder();
			boolean any = false;
			boolean all = true;
			for (int i = 0; i < lines.length; i++)
			{
				if (i > 0)
				{
					sb.append("<br>");
				}
				String line = lines[i];
				List<String> lineColors = Tags.colorTags(line);
				String lzh = lookupPeriodTolerant(Tags.placeholdColors(line), order);
				if (lzh == null)
				{
					// Styled link/quest lines (<u=..>Quest</u>) and struck items are stored plain in the
					// tables; strip styling, match the plain key, and recolour with the line's own colour.
					String plain = Tags.stripStyle(line);
					if (!plain.equals(line) && !plain.trim().isEmpty())
					{
						String pz = lookupPeriodTolerant(plain, order);
						if (pz != null)
						{
							// A single colour tag colours the whole line (quest links etc.); several tags
							// mean highlighted words in base-coloured text - painting everything with the
							// first highlight looks wrong, keep the base colour instead.
							int wrap = lineColors.size() > 1 ? colorRgb : Tags.firstColor(line, colorRgb);
							lzh = "<col=" + Tags.hex(wrap) + ">" + pz + "</col>";
							if (lineColors.size() > 1 && collectSource != null)
							{
								// highlights lost: collect the coloured key so the data gains a row keeping them
								missing.record(colouredCollectKey(line), collectSource, "", "");
							}
						}
					}
				}
				if (lzh == null && aiFallback)
				{
					// Same scheme as plainColored: opening <col=..> tags become <colNum0>, ... before
					// the AI sees the line, and the reply only gets the existing count guard (a reply
					// that dropped or reordered placeholders is stripped to a single colour).
					lzh = aiLine(Tags.placeholdColors(line), persist, allowRequests, permit, playerChat);
					if (lzh != null && !lineColors.isEmpty()
							&& Tags.placeholderCount(lzh) != lineColors.size())
					{
						lzh = Tags.stripColorPlaceholders(lzh);
					}
				}
				if (lzh != null)
				{
					sb.append(Tags.restoreColors(lzh, lineColors));
					any = true;
				}
				else
				{
					sb.append(line); // leave the original (with real colours) so English stays coloured
					if (WORDY.matcher(Tags.stripCol(line)).find())
					{
						all = false; // a real line is still untranslated (table miss + AI not ready)
						if (collectSource != null)
						{
							missing.record(collectKey(line), collectSource, "", "");
						}
					}
				}
			}
			// A line the collector rejects as half a sentence means the client wrapped one sentence; only
			// the whole text is a usable key. Independent stacked lines stay per-line.
			if (!all && collectSource != null && hasFragmentLine(lines))
			{
				missing.record(collectKey(text), collectSource, "", "");
			}
			if (!any)
			{
				return null;
			}
			// Every line that hit was English-only: nothing to draw, leave the widget as the client drew it.
			String img = render(sb.toString(), colorRgb, maxChars, size);
			return img == null ? null : new Rendered(img, all);
		}
		if (collectSource != null && !text.contains("<br>"))
		{
			missing.record(collectKey(text), collectSource, "", "");
		}
		return null;
	}

	private static boolean hasFragmentLine(String[] lines)
	{
		for (String line : lines)
		{
			if (MissingCollector.isFragment(Tags.stripTags(line)))
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * Collection form of a UI line: the exact key the lookups use (colours placeholded, styling
	 * stripped) with the local player's name masked, so collected rows are directly usable table keys.
	 * Nearby players' names are masked too (trade / friends-style panels show them in static labels,
	 * and a name list can't know names it has never seen); a nearby name that collides with an
	 * ordinary word over-masks that word - precision over recall, the pipeline can't un-leak a name.
	 */
	private String collectKey(String s)
	{
		if (s == null || s.isEmpty()) return "";
		return maskNames(Tags.placeholdColors(Tags.stripStyle(s)).trim());
	}

	/** Like {@link #collectKey} but keeps colours as {@code <colNumN>}: for lines whose highlights a plain row loses. */
	private String colouredCollectKey(String s)
	{
		if (s == null || s.isEmpty()) return "";
		String k = Tags.placeholdColors(UNDERLINE_STRIKE.matcher(Tags.expandTokens(s)).replaceAll("")).trim();
		return maskNames(k);
	}

	private static final Pattern UNDERLINE_STRIKE = Pattern.compile("(?i)</?(?:u|str)[^>]*>");

	private String maskNames(String k)
	{
		String name = playerName();
		if (name != null && !name.isEmpty())
		{
			k = k.replace(name, PLAYER_NAME);
		}
		Pattern any = nearbyNamePattern();
		if (any != null)
		{
			k = any.matcher(k).replaceAll(Matcher.quoteReplacement(PLAYER_NAME));
		}
		return k;
	}

	// Tables and live messages disagree on trailing punctuation ("You catch some raw shrimps" in the
	// table vs "...shrimps." in game; label "Sailing:" vs table "Sailing"), so on a miss retry once
	// with it stripped, or with '.' added.
	private String lookupPeriodTolerant(String key, TranslationStore.Category[] order)
	{
		String zh = templateLookup(key, order);
		if (zh != null)
		{
			return zh;
		}
		String t = key.trim();
		if (t.isEmpty())
		{
			return null;
		}
		char last = t.charAt(t.length() - 1);
		if ((last == '.' || last == '!' || last == '?' || last == ':') && !t.endsWith(".."))
		{
			return templateLookup(t.substring(0, t.length() - 1), order);
		}
		if (Character.isLetterOrDigit(last))
		{
			return templateLookup(t + ".", order);
		}
		return null;
	}

	/**
	 * True when the text still holds something the AI could translate: at least one Latin letter after
	 * every {@code <...>} tag / placeholder is removed. Bare numbers and placeholder-only lines
	 * ("{@code <colNum0>429</col>}", "4/187", "{@code <osrscn-name-0>}") are not language - and the
	 * letters inside a placeholder name ("colNum", "osrscn-name") would otherwise satisfy {@link #WORDY},
	 * so the guards in {@code aiTranslate} must run on the stripped text instead.
	 *
	 * <p>Also used by callers that must tell "nothing to translate" from "translation pending" (the side
	 * panel's manual-translate box) instead of waiting for a request that will never be sent.
	 */
	public static boolean hasTranslatableText(String text)
	{
		return HAS_LETTER.matcher(Tags.stripTags(text)).find();
	}

	/** AI-translate one line, but only if it is real prose (skip numbers/symbols like "0/1"). */
	private String aiLine(String line, boolean persist)
	{
		return aiLine(line, persist, true, null, false);
	}

	private String aiLine(String line, boolean persist, boolean allowRequests, AiTranslator.RequestPermit permit, boolean playerChat)
	{
		String t = line.trim();
		if (!WORDY.matcher(t).find())
		{
			return null;
		}
		return aiTranslate(t, true, persist, allowRequests, permit, playerChat);
	}

	private String aiTranslate(String query, boolean protectPlayerNames)
	{
		return aiTranslate(query, protectPlayerNames, true);
	}

	private String aiTranslate(String query, boolean protectPlayerNames, boolean persist)
	{
		return aiTranslate(query, protectPlayerNames, persist, true, null, false);
	}

	private String aiTranslate(String query, boolean protectPlayerNames, boolean persist, boolean allowRequests, AiTranslator.RequestPermit permit, boolean playerChat)
	{
		// Old raw/protected AI cache entries are not evidence that an identity-bearing input is safe.
		if (!playerChat && hasIdentityContext(query)) return null;
		// Every AI dispatch funnels through here, so this is the one place that can keep non-language text
		// off the backend and out of the disk cache. Checked before any key work or dispatch.
		if (!hasTranslatableText(query))
		{
			return null;
		}
		String key = TranslationStore.normalize(query);
		if (!protectPlayerNames)
		{
			return allowRequests ? requestAi(key, persist, permit) : ai.cached(key);
		}
		// Cache first: an entry stored under the raw key was translated with nothing to protect, so on a
		// hit for name-free text this is the very entry the protected path would find - reached without
		// paying for name protection at all. Text that does carry a name is keyed on its placeholder form
		// and deliberately falls through to the full path below, so cache keys are unchanged.
		if (ai.cached(key) != null && !hasProtectableName(query))
		{
			return allowRequests ? requestAi(key, persist, permit) : ai.cached(key);
		}
		ProtectedText p = protectDynamicPlayerNames(query);
		// A line that is nothing but a player name collapses to one <osrscn-name-N> placeholder here - the
		// entry check above cannot see that (the name was Latin), and after the replacement there is no
		// language left, so the protected form must not be dispatched either.
		if (!hasTranslatableText(p.text))
		{
			return null;
		}
		String protectedKey = TranslationStore.normalize(p.text);
		String zh = allowRequests ? requestAi(protectedKey, persist, permit) : ai.cached(protectedKey);
		return zh == null ? null : p.restore(zh);
	}

	private String requestAi(String key, boolean persist, AiTranslator.RequestPermit permit)
	{
		return permit == null ? ai.translate(key, persist) : ai.translate(key, persist, permit);
	}

	/** Cheap "does protection change anything?" test, on the client thread. */
	private boolean hasProtectableName(String text)
	{
		Pattern any = nearbyNamePattern();
		return (any != null && any.matcher(text).find())
				|| TOP_THREE_WERE.matcher(text).find()
				|| TOP_CRAB_WAS.matcher(text).find();
	}

	private ProtectedText protectDynamicPlayerNames(String text)
	{
		ProtectedText p = new ProtectedText(text);
		Pattern any = nearbyNamePattern();
		if (any != null)
		{
			// One pass yields the (usually zero) nearby names actually present, instead of matching the
			// whole nearby-player list against the text name by name.
			Matcher m = any.matcher(text);
			while (m.find())
			{
				p.protectName(m.group());
			}
		}
		for (String name : topThreeNames(text))
		{
			p.protectName(name);
		}
		for (String name : topCrabName(text))
		{
			p.protectName(name);
		}
		return p;
	}

	/** Immutable snapshot of the nearby-name alternation and the tick it was built on. */
	private static final class NearbyNames
	{
		static final NearbyNames EMPTY = new NearbyNames(Integer.MIN_VALUE, null);

		final int tick;
		final Pattern any; // alternation over every nearby name, longest first; null when there are none

		NearbyNames(int tick, Pattern any)
		{
			this.tick = tick;
			this.any = any;
		}
	}

	/**
	 * One pattern matching any nearby player's name, rebuilt at most once per game tick. Rebuilding the
	 * list and compiling one Pattern per name on every call was the crowded-place lag: at a busy Grand
	 * Exchange that was ~150 Pattern.compile per untranslated line per frame. Up to a tick of staleness is
	 * harmless - AI translation is asynchronous and lands seconds later anyway.
	 *
	 * <p>Client thread only (reads the player list).
	 */
	private Pattern nearbyNamePattern()
	{
		int tick = client.getTickCount();
		NearbyNames cached = nearby;
		if (cached.tick == tick)
		{
			return cached.any;
		}
		Pattern any = compileNames(currentPlayerNames());
		nearby = new NearbyNames(tick, any);
		return any;
	}

	/** Names are joined longest-first so a name that is a prefix of a longer one can't win over it. */
	private static Pattern compileNames(List<String> names)
	{
		if (names.isEmpty())
		{
			return null;
		}
		StringBuilder sb = new StringBuilder("(?<![A-Za-z0-9_])(?:");
		for (int i = 0; i < names.size(); i++)
		{
			if (i > 0)
			{
				sb.append('|');
			}
			sb.append(Pattern.quote(names.get(i)));
		}
		return Pattern.compile(sb.append(")(?![A-Za-z0-9_])").toString());
	}

	private List<String> currentPlayerNames()
	{
		List<String> names = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		if (client.getLocalPlayer() != null)
		{
			addName(names, seen, client.getLocalPlayer().getName());
		}
		List<Player> players = client.getPlayers();
		if (players == null)
		{
			return names;
		}
		for (Player p : players)
		{
			if (p != null)
			{
				addName(names, seen, p.getName());
			}
		}
		names.sort(Comparator.comparingInt(String::length).reversed());
		return names;
	}

	private static void addName(List<String> names, Set<String> seen, String name)
	{
		if (name == null)
		{
			return;
		}
		String n = name.trim();
		if (!n.isEmpty() && seen.add(n))
		{
			names.add(n);
		}
	}

	private static void addName(List<String> names, String name)
	{
		if (name == null)
		{
			return;
		}
		String n = name.trim();
		if (!n.isEmpty() && !names.contains(n))
		{
			names.add(n);
		}
	}

	private static List<String> topThreeNames(String text)
	{
		List<String> out = new ArrayList<>();
		Matcher m = TOP_THREE_WERE.matcher(text);
		if (!m.find())
		{
			return out;
		}
		for (String part : m.group(2).split("\\s*(?:,|&|\\band\\b)\\s*"))
		{
			String name = part.trim();
			if (looksLikePlayerName(name))
			{
				addName(out, name);
			}
		}
		return out;
	}

	private static List<String> topCrabName(String text)
	{
		List<String> out = new ArrayList<>(1);
		Matcher m = TOP_CRAB_WAS.matcher(text);
		if (m.find())
		{
			String name = m.group(1).trim();
			if (looksLikePlayerName(name))
			{
				out.add(name);
			}
		}
		return out;
	}

	private static boolean looksLikePlayerName(String name)
	{
		int len = name.length();
		return len >= 1 && len <= 12
				&& PLAYER_NAME_CHARS.matcher(name).matches()
				&& HAS_LETTER.matcher(name).find();
	}

	private static final class ProtectedText
	{
		private final Map<String, String> replacements = new LinkedHashMap<>();
		private String text;

		private ProtectedText(String text)
		{
			this.text = text;
		}

		private void protectName(String name)
		{
			if (name == null || name.isEmpty())
			{
				return;
			}
			String placeholder = placeholderFor(name);
			Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(name) + "(?![A-Za-z0-9_])");
			Matcher m = p.matcher(text);
			StringBuffer sb = new StringBuffer();
			boolean found = false;
			while (m.find())
			{
				found = true;
				m.appendReplacement(sb, Matcher.quoteReplacement(placeholder));
			}
			if (found)
			{
				m.appendTail(sb);
				text = sb.toString();
				replacements.putIfAbsent(placeholder, name);
			}
		}

		private String placeholderFor(String name)
		{
			for (Map.Entry<String, String> e : replacements.entrySet())
			{
				if (e.getValue().equals(name))
				{
					return e.getKey();
				}
			}
			return "<osrscn-name-" + replacements.size() + ">";
		}

		private String restore(String zh)
		{
			String out = zh;
			for (Map.Entry<String, String> e : replacements.entrySet())
			{
				out = out.replace(e.getKey(), e.getValue());
			}
			return out;
		}
	}

	/**
	 * Number-templated table lookup; returns the raw Chinese (numbers substituted back) or null. The
	 * input may carry {@code <colNumN>} colour placeholders; numbers inside any {@code <...>} tag are
	 * left alone so those placeholders survive.
	 */
	private String templateLookup(String text, TranslationStore.Category[] order)
	{
		if (text.trim().isEmpty())
		{
			return null;
		}
		// Letter-free text (bare numbers, "31/31", "200!") needs no translation - and looking it up is
		// actively dangerous: the period-tolerant retry once matched a dialogue row "31." -> "31岁。",
		// painting every widget that showed 31. Dialogue lookups use lookupAny, not this path.
		if (!HAS_LETTER.matcher(Tags.stripColorPlaceholders(text)).find())
		{
			return null;
		}
		String playerList = playerListTemplateLookup(text);
		if (playerList != null)
		{
			return playerList;
		}
		List<String> nums = new ArrayList<>();
		String tpl = templatizeNumbers(text, nums);
		// Price lines render from the name table first, so every item is consistent (and beats the older
		// per-item cache entries with mixed wording).
		String zh = priceLineLookup(tpl, order);
		if (zh == null)
		{
			zh = lookupAnyOf(tpl, order);
		}
		if (zh == null)
		{
			zh = syntheticLookup(tpl, order);
		}
		if (zh == null && !nums.isEmpty())
		{
			zh = lookupAnyOf(text, order); // some entries are stored without number placeholders
			if (zh == null)
			{
				zh = syntheticLookup(text, order);
			}
		}
		if (zh == null)
		{
			return null;
		}
		for (int k = 0; k < nums.size(); k++)
		{
			zh = zh.replace("<Num" + k + ">", nums.get(k));
		}
		return zh;
	}

	/**
	 * Render an examine "Price of <item>: GE average <Num0> HA value <Num1>" line from the name table:
	 * the item name is looked up (incl. a leading "<Num> x " quantity), GE/HA wording is fixed, and the
	 * number placeholders are kept for the caller to substitute back. Returns null for non-price lines or
	 * when the item is not in the tables (so the caller falls back to a cached entry or the AI). Ground-item
	 * overhead prices are drawn by another plugin's overlay and are out of scope here.
	 */
	private String priceLineLookup(String text, TranslationStore.Category[] order)
	{
		String plain = Tags.stripColorPlaceholders(text);
		Matcher m = PRICE_LINE.matcher(plain);
		if (!m.matches())
		{
			return null;
		}
		String item = m.group(1).trim();
		String details = m.group(2).trim();
		String qty = null;
		Matcher q = PRICE_QTY.matcher(item);
		if (q.matches())
		{
			qty = q.group(1);
			item = q.group(2).trim();
		}
		String nameZh = lookupAnyOf(item, order);
		if (nameZh == null)
		{
			return null;
		}
		StringBuilder sb = new StringBuilder();
		if (qty != null)
		{
			sb.append(qty).append(" × ");
		}
		sb.append(nameZh).append("价格：");
		boolean any = false;
		Matcher ge = GE_AVERAGE.matcher(details);
		if (ge.find())
		{
			sb.append("GE 均价 ").append(ge.group(1));
			any = true;
		}
		Matcher ha = HA_VALUE.matcher(details);
		if (ha.find())
		{
			if (any)
			{
				sb.append('，');
			}
			sb.append("HA 估值 ").append(ha.group(1));
			any = true;
		}
		Matcher ea = PRICE_EACH.matcher(details);
		if (ea.find())
		{
			sb.append("（每个 ").append(ea.group(1)).append('）');
		}
		return any ? sb.toString() : null;
	}

	private String geItemLookup(String name, TranslationStore.Category[] order)
	{
		String zh = lookupAnyOf(name, order);
		if (zh == null && name.endsWith("."))
		{
			zh = lookupAnyOf(name.substring(0, name.length() - 1), order);
		}
		// Preserve the qualifier when a GE item label adds the known membership suffix.
		if (zh == null && name.endsWith(" (Members)"))
		{
			String base = lookupAnyOf(name.substring(0, name.length() - " (Members)".length()), order);
			if (base != null) zh = base + "（会员）";
		}
		return zh;
	}

	private String syntheticLookup(String text, TranslationStore.Category[] order)
	{
		Matcher ge = GE_TRADE_LINE.matcher(text);
		if (ge.matches())
		{
			String zhName = geItemLookup(Tags.stripColorPlaceholders(ge.group(3)).trim(), order);
			return zhName == null ? null
					: "大交易所：已完成" + ("buying".equalsIgnoreCase(ge.group(1)) ? "购买" : "出售")
					+ " " + ge.group(2) + " × " + zhName + "。";
		}
		Matcher offer = GE_OFFER_LINE.matcher(text);
		if (offer.matches())
		{
			String zhName = lookupAnyOf(Tags.stripColorPlaceholders(offer.group(3)).trim(), order);
			return zhName == null ? null
					: ("Buy".equalsIgnoreCase(offer.group(1)) ? "购买" : "出售")
					+ "：" + offer.group(2) + " × " + zhName;
		}

		Matcher done = GE_DONE_LINE.matcher(text);
		if (done.matches())
		{
			String zhName = geItemLookup(Tags.stripColorPlaceholders(done.group(2)).trim(), order);
			if (zhName == null)
			{
				return null;
			}
			String verb = done.group(1).toLowerCase(java.util.Locale.ROOT);
			String zhVerb = "bought".equals(verb) ? "已购买"
					: "sold".equals(verb) ? "已售出"
					: "buying".equals(verb) ? "购买中" : "出售中";
			return zhVerb + "：" + zhName;
		}

		Matcher quest = QUEST_STATE_LINE.matcher(text);
		if (quest.matches())
		{
			String zhName = lookupAnyOf(quest.group(1).trim(), order);
			String zhState = lookupAnyOf(quest.group(2), order);
			return zhName == null || zhState == null ? null : "任务：" + zhName + "（" + zhState + "）";
		}

		Matcher done2 = QUEST_DONE_LINE.matcher(Tags.stripColorPlaceholders(text).trim());
		if (done2.matches())
		{
			String zhName = lookupCompletedQuest(done2.group(1).trim(), order);
			if (zhName == null)
			{
				return null;
			}
			boolean bang = zhName.endsWith("！") || zhName.endsWith("!");
			return "你已完成任务：" + zhName + (bang ? "" : "！");
		}

		Matcher congrats = QUEST_DONE_CHAT.matcher(Tags.stripColorPlaceholders(text).trim());
		if (congrats.matches())
		{
			String questName = congrats.group(1).trim();
			String zhName = lookupAnyOf(questName, order);
			// This control token prefixes quest titles in completion chat; keep exact keys first.
			if (zhName == null && questName.startsWith("@q_mes@"))
			{
				zhName = lookupAnyOf(questName.substring("@q_mes@".length()), order);
			}
			return zhName == null ? null : "恭喜，你完成了一个任务：" + zhName;
		}

		Matcher xp = SKILL_XP_LINE.matcher(Tags.stripColorPlaceholders(text).trim());
		if (xp.matches())
		{
			String zhSkill = lookupAnyOf(xp.group(2), order);
			return zhSkill == null ? null : xp.group(1) + "点" + zhSkill + "经验值";
		}

		Matcher members = MEMBERS_LINE.matcher(text);
		if (members.matches())
		{
			String name = Tags.stripColorPlaceholders(members.group(1)).trim();
			String zhName = lookupAnyOf(name, order);
			return zhName == null ? null : "会员：" + zhName;
		}

		Matcher monster = MONSTER_LINE.matcher(text);
		if (monster.matches())
		{
			String name = Tags.stripColorPlaceholders(monster.group(1)).trim();
			String zhName = lookupAnyOf(name, order);
			return zhName == null ? null : "怪物：" + zhName;
		}

		Matcher caTitle = CA_TITLE_LINE.matcher(text);
		if (caTitle.matches())
		{
			// Boss names live in the NAME table ("Shellbane gryphon", "Maggot King", ...), usually without
			// the game's article; a few page titles carry it ("Combat Achievements - The Maggot King"), so
			// a miss retries without the leading "The ". The NAME table is tried before the generic UI
			// order because it is the curated entity spelling: the interface table also contains a few
			// demo/skill-guide rows with a different translation of the same boss, and the CA page title
			// must match the CA task rows rather than whichever table happens to come first. Still unknown
			// -> null, which keeps the existing table-then-AI fallback (and its missing-row collection).
			String boss = Tags.stripStyle(caTitle.group(1)).trim();
			String zhBoss = nameTranslation(boss);
			if (zhBoss == null && boss.regionMatches(true, 0, "The ", 0, 4))
			{
				zhBoss = nameTranslation(boss.substring(4).trim());
			}
			if (zhBoss == null)
			{
				zhBoss = lookupAnyOf(boss, order);
				if (zhBoss == null && boss.regionMatches(true, 0, "The ", 0, 4))
				{
					zhBoss = lookupAnyOf(boss.substring(4).trim(), order);
				}
			}
			return zhBoss == null ? null : "战斗成就 - " + zhBoss;
		}

		Matcher requires = REQUIRES_LINE.matcher(text);
		if (!requires.matches())
		{
			return null;
		}
		String[] parts = requires.group(1).split("\\s*,\\s*");
		StringBuilder sb = new StringBuilder("需要：");
		boolean translatedAny = false;
		for (int i = 0; i < parts.length; i++)
		{
			if (i > 0)
			{
				sb.append('，');
			}
			String part = parts[i].trim();
			String translated = translateRequirementPart(part, order);
			if (translated != null)
			{
				sb.append(translated);
				translatedAny = true;
			}
			else
			{
				sb.append(part);
			}
		}
		return translatedAny ? sb.toString() : null;
	}

	private String translateRequirementPart(String part, TranslationStore.Category[] order)
	{
		Matcher level = LEVEL_REQUIREMENT.matcher(part);
		if (level.matches())
		{
			String skill = Tags.stripColorPlaceholders(level.group(3)).trim();
			String zhSkill = lookupAnyOf(skill, order);
			if (zhSkill == null)
			{
				return null;
			}
			String open = level.group(1) == null ? "" : level.group(1);
			String close = level.group(4) == null ? "" : level.group(4);
			return open + level.group(2) + "级" + zhSkill + close;
		}

		String clean = Tags.stripColorPlaceholders(part).trim();
		String zh = lookupAnyOf(clean, order);
		return zh == null ? null : zh;
	}

	// "<level> <skill>" inside a diary requirement, e.g. "65 Slayer" -> "65级杀戮者".
	private static final Pattern REQ_SEG_LEVEL = Pattern.compile("^(\\d+)\\s+(.+)$");

	/**
	 * Translate a whole reconstructed journal task (prose, usually not in any table) to plain Chinese:
	 * the translation table first (so a hand-fixed entry wins), then the AI backend when {@code aiFallback}
	 * is on. Returns {@code null} when not translatable right now (table miss + AI off, or AI pending), so
	 * the caller leaves the task in English. Used by the experimental achievement/quest journal rebuild,
	 * which renders the colour-carrying requirement separately (see {@link #translateReqSegment}).
	 */
	public String translateJournalSentence(String plain, boolean aiFallback)
	{
		return translateJournalSentence(plain, aiFallback, "", true);
	}

	/**
	 * @param subCategory provenance tag for collected rows ({@code "skillguide860"} for the group-860
	 *                    reflow), so the reflow pipeline can route by source
	 * @param collect     false while the source frame is still settling: no missing row is written and
	 *                    the AI result stays memory-only, so mid-relayout scrambles never persist
	 */
	public String translateJournalSentence(String plain, boolean aiFallback, String subCategory, boolean collect)
	{
		if (plain == null || plain.trim().isEmpty())
		{
			return "";
		}
		String zh = lookupPeriodTolerant(plain, UI_ORDER);
		if (zh != null)
		{
			return zh;
		}
		// A re-layout can drop the run's leading word(s), so the composed key misses a table entry that
		// hit on the first visit; heal from the known key instead of collecting the drifted variant.
		zh = store.lookupProseDrift(plain);
		if (zh != null)
		{
			return zh;
		}
		// Capture the verbatim reconstructed journal sentence (quest journal / achievement diary) so it
		// can be batch-translated and baked into the tables later. This is the only drift-free source for
		// journal recaps: they are server-sent, absent from both the cache dump and (accurately) the wiki.
		if (collect)
		{
			missing.record(collectKey(plain), "journal", subCategory, "");
		}
		return aiFallback ? aiLine(plain, collect) : null;
	}

	// Sentinel: this requirement segment carries a real name that the AI is still translating, so the
	// whole task should be retried next tick rather than rendered half-translated.
	public static final String REQ_PENDING = "\000PENDING\000";

	/**
	 * Translate one diary requirement segment ("65 Slayer", "Started Desert Treasure I", "Eagles' Peak")
	 * to Chinese, preserving any leading/trailing spaces. Skills become "&lt;level&gt;级&lt;skill&gt;".
	 * Names come from the tables first; missing names fall back to the AI backend when {@code aiFallback}
	 * is on. Returns the segment unchanged when it is punctuation, or a name that can't be translated
	 * (AI off / not in tables); returns {@link #REQ_PENDING} when a name's AI translation is still in
	 * flight, so the caller can retry instead of showing English.
	 */
	public String translateReqSegment(String seg, boolean aiFallback)
	{
		if (seg == null || seg.isEmpty())
		{
			return seg;
		}
		int a = 0;
		int b = seg.length();
		while (a < b && seg.charAt(a) == ' ')
		{
			a++;
		}
		while (b > a && seg.charAt(b - 1) == ' ')
		{
			b--;
		}
		String core = seg.substring(a, b);
		if (core.isEmpty())
		{
			return seg;
		}
		if (hasIdentityContext(seg))
		{
			String whole = lookupPeriodTolerant(Tags.placeholdColors(core), UI_ORDER);
			return whole == null ? seg : seg.substring(0, a) + Tags.restoreColors(whole, Tags.colorTags(core)) + seg.substring(b);
		}
		String zh = translateReqCore(core, aiFallback);
		//noinspection StringEquality
		if (zh == REQ_PENDING)
		{
			return REQ_PENDING;
		}
		return zh == null ? seg : seg.substring(0, a) + zh + seg.substring(b);
	}

	/** @return Chinese, {@code null} to leave {@code core} as-is, or {@link #REQ_PENDING} if AI in flight. */
	private String translateReqCore(String core, boolean aiFallback)
	{
		Matcher level = REQ_SEG_LEVEL.matcher(core);
		if (level.matches())
		{
			String skill = level.group(2).trim();
			String zhSkill = reqName(skill, aiFallback);
			//noinspection StringEquality
			if (zhSkill == REQ_PENDING)
			{
				return REQ_PENDING;
			}
			return zhSkill == null ? null : level.group(1) + "级" + zhSkill;
		}
		if (core.startsWith("Started "))
		{
			String quest = core.substring("Started ".length()).trim();
			String zhQuest = reqName(quest, aiFallback);
			//noinspection StringEquality
			if (zhQuest == REQ_PENDING)
			{
				return REQ_PENDING;
			}
			return zhQuest == null ? null : "开始" + zhQuest;
		}
		return reqName(core, aiFallback);
	}

	/** Look a requirement name up in the tables, then AI; {@link #REQ_PENDING} while AI is in flight. */
	private String reqName(String name, boolean aiFallback)
	{
		String zh = lookupAnyOf(name, UI_ORDER);
		if (zh != null)
		{
			return zh;
		}
		if (aiFallback && WORDY.matcher(name).find())
		{
			String ai = aiLine(name, true);
			return ai != null ? ai : REQ_PENDING;
		}
		return null; // punctuation, or no AI: leave as-is
	}

	/**
	 * Replace numbers with {@code <Num0>}, {@code <Num1>}, ... but skip over {@code <...>} tags, so colour
	 * placeholders ({@code <colNum0>}) and {@code <br>} keep their digits.
	 */
	private static String templatizeNumbers(String s, List<String> numsOut)
	{
		StringBuilder out = new StringBuilder(s.length() + 8);
		int i = 0;
		int n = s.length();
		while (i < n)
		{
			char c = s.charAt(i);
			if (c == '<')
			{
				int end = s.indexOf('>', i);
				if (end != -1)
				{
					out.append(s, i, end + 1);
					i = end + 1;
					continue;
				}
			}
			if (Character.isDigit(c))
			{
				Matcher m = NUMBER.matcher(s);
				if (m.find(i) && m.start() == i)
				{
					out.append("<Num").append(numsOut.size()).append('>');
					numsOut.add(m.group());
					i = m.end();
					continue;
				}
			}
			out.append(c);
			i++;
		}
		return out.toString();
	}

	private String playerListTemplateLookup(String text)
	{
		Matcher m = TOP_THREE_WERE.matcher(text);
		if (m.find())
		{
			List<String> names = topThreeNames(text);
			if (names.size() == 3)
			{
				String query = m.replaceFirst(Matcher.quoteReplacement(
						m.group(1) + "[player 1], [player 2], & [player 3]" + m.group(3)));
				String zh = store.lookupAny(query);
				if (zh != null)
				{
					for (int i = 0; i < names.size(); i++)
					{
						String name = names.get(i);
						int n = i + 1;
						zh = zh.replace("[player " + n + "]", name).replace("[player" + n + "]", name);
					}
					return zh;
				}
			}
		}
		m = TOP_CRAB_WAS.matcher(text);
		if (!m.find())
		{
			return null;
		}
		String name = m.group(1).trim();
		if (!looksLikePlayerName(name))
		{
			return null;
		}
		String zh = store.lookupAny("The top crab crusher was [player]" + m.group(2));
		return zh == null ? null : zh.replace("[player]", name);
	}

	// Lowest-priority sweep when the scene's own order misses every table, so a translation filed under a
	// category that order doesn't list still resolves instead of being lost forever. Dialogue tables stay
	// last (experimental dead last) so any curated table the scene already tried keeps priority.
	private static final TranslationStore.Category[] FALLBACK_ALL = {
			TranslationStore.Category.NAME, TranslationStore.Category.INTERFACE,
			TranslationStore.Category.GAME_TEXT, TranslationStore.Category.EXAMINE,
			TranslationStore.Category.SUPPLEMENT, TranslationStore.Category.LVL_UP,
			TranslationStore.Category.ACTIONS, TranslationStore.Category.INVENTORY_ACTIONS,
			TranslationStore.Category.DIALOGUE, TranslationStore.Category.DIALOGUE_EXPERIMENTAL,
	};

	private static boolean inOrder(TranslationStore.Category[] order, TranslationStore.Category c)
	{
		for (TranslationStore.Category o : order)
		{
			if (o == c)
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * Quest title from "You have completed X!". The game adds a lowercase article ("the Waterfall
	 * Quest") and its closing "!" swallows a title's own one ("Scrambled!"). Exact keys win.
	 */
	private String lookupCompletedQuest(String questName, TranslationStore.Category[] order)
	{
		String zh = lookupAnyOf(questName, order);
		if (zh == null)
		{
			zh = lookupAnyOf(questName + "!", order);
		}
		if (zh == null && questName.startsWith("the ") && !questName.regionMatches(true, 4, "the ", 0, 4))
		{
			String bare = questName.substring(4);
			zh = lookupAnyOf(bare, order);
			if (zh == null)
			{
				zh = lookupAnyOf(bare + "!", order);
			}
		}
		return zh;
	}

	private String lookupAnyOf(String key, TranslationStore.Category[] order)
	{
		String k = TranslationStore.normalize(key); // normalize once, not per category
		for (TranslationStore.Category c : order)
		{
			String zh = store.lookupNormalized(c, k);
			if (zh != null)
			{
				return zh;
			}
		}
		// P4: case-insensitive fallback (game text capitalises names the table stores lower-cased)
		String lower = k.toLowerCase();
		for (TranslationStore.Category c : order)
		{
			String zh = store.lookupLower(c, lower);
			if (zh != null)
			{
				return zh;
			}
		}
		// Universal last resort: try every category the scene's order skipped (lowest priority).
		for (TranslationStore.Category c : FALLBACK_ALL)
		{
			if (inOrder(order, c))
			{
				continue;
			}
			String zh = store.lookupNormalized(c, k);
			if (zh == null)
			{
				zh = store.lookupLower(c, lower);
			}
			if (zh != null)
			{
				return zh;
			}
		}
		return null;
	}

	/**
	 * NAME-table translation for one entity name, exact then case-insensitive; null when unknown.
	 * Kept separate from {@link #lookupAnyOf} so callers that need the curated entity spelling (CA boss
	 * titles) do not get the interface/game-text row that happens to come first in their lookup order.
	 */
	private String nameTranslation(String name)
	{
		if (name == null || name.isEmpty() || store == null)
		{
			return null;
		}
		String zh = store.lookup(TranslationStore.Category.NAME, name);
		if (zh != null)
		{
			return zh;
		}
		return store.lookupLower(TranslationStore.Category.NAME,
				TranslationStore.normalize(name).toLowerCase(java.util.Locale.ROOT));
	}

	public void clearAiCache()
	{
		ai.clearCache();
	}

	private String playerName()
	{
		if (client.getLocalPlayer() != null)
		{
			return client.getLocalPlayer().getName();
		}
		return null;
	}
}
