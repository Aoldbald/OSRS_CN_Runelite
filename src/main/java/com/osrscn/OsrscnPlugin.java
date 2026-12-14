package com.osrscn;

import com.google.inject.Provides;
import com.osrscn.glyph.GlyphService;
import com.osrscn.hooks.ChatHandler;
import com.osrscn.hooks.DialogueHandler;
import com.osrscn.hooks.InterfaceTranslator;
import com.osrscn.hooks.MenuTranslator;
import com.osrscn.hooks.OverheadHandler;
import com.osrscn.sprite.SpriteOverrides;
import com.osrscn.translate.AiTranslator;
import com.osrscn.translate.MissingCollector;
import com.osrscn.translate.MissingUploader;
import com.osrscn.translate.TranslationStore;
import com.osrscn.translate.Translator;
import com.osrscn.ui.HoverTooltipOverlay;
import com.osrscn.ui.LoginBanner;
import com.osrscn.ui.ToggleOverlay;
import com.osrscn.ui.OsrscnPanel;
import java.awt.image.BufferedImage;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.BeforeRender;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.MenuOpened;
import net.runelite.api.events.ScriptCallbackEvent;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.externalplugins.ExternalPluginManager;
import net.runelite.client.externalplugins.PluginHubManifest;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.Filepath;
import net.runelite.client.util.HotkeyListener;

@Slf4j
@PluginDescriptor(
		name = "OSRSCN",
		internalName = "osrscn",
		legacyDataDirectory = "osrscn",
		description = "Lightweight Simplified Chinese translation for OSRS (lookup + local AI translation for missing text)."
)
public class OsrscnPlugin extends Plugin
{
	@Inject
	private Client client;
	@Inject
	private ClientThread clientThread;
	@Inject
	private KeyManager keyManager;
	@Inject
	private OsrscnConfig config;
	@Inject
	private ConfigManager configManager;
	@Inject
	private ToggleService toggle;
	@Inject
	private TranslationStore store;
	@Inject
	private Translator translator;
	@Inject
	private AiTranslator aiTranslator;
	@Inject
	private MissingCollector missingCollector;
	@Inject
	private MissingUploader missingUploader;
	@Inject
	private DialogueHandler dialogueHandler;
	@Inject
	private MenuTranslator menuTranslator;
	@Inject
	private InterfaceTranslator interfaceTranslator;
	@Inject
	private OverheadHandler overheadHandler;
	@Inject
	private ChatHandler chatHandler;
	@Inject
	private GlyphService glyph;
	@Inject
	private OverlayManager overlayManager;
	@Inject
	private HoverTooltipOverlay hoverTooltipOverlay;
	@Inject
	private ToggleOverlay toggleOverlay;
	@Inject
	private LoginBanner loginBanner;
	@Inject
	private SpriteOverrides spriteOverrides;
	@Inject
	private ClientToolbar clientToolbar;
	@Inject
	private OsrscnPanel panel;

	// Glyph pre-warm pace: characters registered per client tick. Small enough that the one-off warm
	// (~thousands of chars) stays well under a frame; the lazy path still covers anything not yet warmed.
	private static final int PREWARM_CODEPOINTS_PER_TICK = 8;

	/** Official QQ group. Shown in the side panel and in the login notice. */
	public static final String QQ_GROUP = "978108806";

	// Origin notice printed once per login, so a repackaged/resold copy is easy to spot. Orange is one of
	// the pre-warmed glyph colours, so it needs no extra sprite uploads.
	// The chatbox draws on parchment by default and on the game world when transparency is on, so one
	// colour cannot read on both: pale orange vanishes against parchment, dark red vanishes against the
	// world. Pick per mode, like the client does for its own messages.
	private static final int NOTICE_RGB_OPAQUE = 0x8f1010;
	private static final int NOTICE_RGB_TRANSPARENT = 0xff981f;
	private static final long NOTICE_TIMEOUT_MS = 15_000;

	private boolean announced;
	// volatile: armed from startUp / cleared from shutDown (plugin thread), drained on the client thread
	private volatile boolean noticeDone;  // this login already had its notice handled
	private volatile long noticeDeadline; // >0 while the notice is queued, waiting for its glyphs to upload
	private NavigationButton navButton;
	private final HotkeyListener toggleHotkey = new HotkeyListener(() -> config.toggleHotkey())
	{
		@Override
		public void hotkeyPressed()
		{
			clientThread.invoke(() ->
			{
				boolean zh = toggle.toggle();
				if (zh)
				{
					// switching back to Chinese: re-translate chat history; dialogue/interface
					// re-translate themselves on the next tick scan.
					chatHandler.goChinese();
				}
				else
				{
					// switching to English: actively put the original text back so it's instant
					dialogueHandler.restore();
					interfaceTranslator.restore();
					overheadHandler.clear();
					chatHandler.goEnglish();
				}
				toggleOverlay.flash(zh ? "中文" : "English");
			});
		}
	};

	private final HotkeyListener clearCacheHotkey = new HotkeyListener(() -> config.clearCacheHotkey())
	{
		@Override
		public void hotkeyPressed()
		{
			translator.clearAiCache();
			toggleOverlay.flash("已清缓存");
		}
	};

	@Provides
	OsrscnConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(OsrscnConfig.class);
	}

	private static boolean uiFontPatched = false;
	private static javax.swing.Timer uiFontTimer;

	private static boolean hasCjk(String s)
	{
		for (int i = 0; i < s.length(); i++)
		{
			if (s.charAt(i) >= 0x3400 && s.charAt(i) <= 0x9FFF)
			{
				return true;
			}
		}
		return false;
	}

	// Force a CJK-capable font onto any label/button/text component that shows CJK text in a font
	// that can't render it (e.g. RuneLite's @ConfigSection titles are set explicitly to the
	// Latin-only RuneScape font). Latin-only and already-OK components are left untouched.
	private static void fixCjkFonts(java.awt.Component c)
	{
		String text = null;
		if (c instanceof javax.swing.JLabel)
		{
			text = ((javax.swing.JLabel) c).getText();
		}
		else if (c instanceof javax.swing.AbstractButton)
		{
			text = ((javax.swing.AbstractButton) c).getText();
		}
		else if (c instanceof javax.swing.text.JTextComponent)
		{
			text = ((javax.swing.text.JTextComponent) c).getText();
		}
		java.awt.Font f = c.getFont();
		if (text != null && f != null && hasCjk(text) && f.canDisplayUpTo(text) != -1)
		{
			c.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, f.getStyle(), f.getSize()));
		}
		if (c instanceof java.awt.Container)
		{
			for (java.awt.Component child : ((java.awt.Container) c).getComponents())
			{
				fixCjkFonts(child);
			}
		}
	}

	// macOS' default Swing UI font has no CJK glyphs and no fallback, so RuneLite renders our
	// Chinese config text as tofu boxes. On macOS only: retarget the default UI fonts to logical
	// "SansSerif" (which has a CJK fallback on macOS) for the bulk of the panel, then keep sweeping
	// open windows for any component still showing CJK in a non-CJK font (RuneLite sets some fonts
	// explicitly, e.g. the orange @ConfigSection titles). No-op on Windows/Linux.
	private static void ensureCjkUiFontOnMac()
	{
		if (uiFontPatched
				|| !System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac"))
		{
			return;
		}
		uiFontPatched = true;
		javax.swing.SwingUtilities.invokeLater(() ->
		{
			javax.swing.UIDefaults defaults = javax.swing.UIManager.getLookAndFeelDefaults();
			for (Object key : defaults.keySet().toArray())
			{
				if (defaults.get(key) instanceof java.awt.Font)
				{
					java.awt.Font f = (java.awt.Font) defaults.get(key);
					javax.swing.UIManager.put(key,
							new javax.swing.plaf.FontUIResource(java.awt.Font.SANS_SERIF, f.getStyle(), f.getSize()));
				}
			}
			// config panels are built lazily and set some fonts explicitly, so sweep periodically
			uiFontTimer = new javax.swing.Timer(500, e ->
			{
				for (java.awt.Window w : java.awt.Window.getWindows())
				{
					fixCjkFonts(w);
				}
			});
			uiFontTimer.start();
			for (java.awt.Window w : java.awt.Window.getWindows())
			{
				javax.swing.SwingUtilities.updateComponentTreeUI(w);
			}
		});
	}

	// Queued on the EDT after any pending patch runnable, so it also catches a timer created just
	// before shutdown. Resets the guard so a re-enable can re-patch.
	private static void stopMacUiFontSweep()
	{
		javax.swing.SwingUtilities.invokeLater(() ->
		{
			if (uiFontTimer != null)
			{
				uiFontTimer.stop();
				uiFontTimer = null;
			}
			uiFontPatched = false;
		});
	}

	@Override
	protected void startUp() throws java.io.IOException
	{
		// Must stay the first thing here: RuneLite moves the legacy ~/.runelite/osrscn folder into
		// plugin-data on this first call, and skips the move if anything created the target before it.
		Filepath pluginDirectory = getPluginDirectory();
		pluginDirectory.createDirectories();
		store.setDirectory(pluginDirectory);
		aiTranslator.setDirectory(pluginDirectory);
		missingCollector.setDirectory(pluginDirectory);
		glyph.setDirectory(pluginDirectory);
		ensureCjkUiFontOnMac();
		store.setBaseUrl(config.dataBaseUrl());
		store.loadAsync();
		aiTranslator.preloadAsync();
		glyph.reloadFont();
		keyManager.registerKeyListener(toggleHotkey);
		keyManager.registerKeyListener(clearCacheHotkey);
		overlayManager.add(hoverTooltipOverlay);
		overlayManager.add(toggleOverlay);
		loginBanner.apply();
		spriteOverrides.install();
		addPanel();
		// say so whenever collected words actually leave the machine: silence looks broken, and the
		// person the data belongs to should be able to see it happen
		missingUploader.setUploadListener(rows -> chat("已上传 " + rows + " 条缺词，谢谢"));
		missingUploader.start();
		// enabled mid-session: no LOGGED_IN event is coming, so arm the notice here instead
		if (client.getGameState() == GameState.LOGGED_IN)
		{
			armLoginNotice();
		}
		log.info("OSRSCN started");
	}

	@Override
	protected void shutDown()
	{
		keyManager.unregisterKeyListener(toggleHotkey);
		keyManager.unregisterKeyListener(clearCacheHotkey);
		overlayManager.remove(hoverTooltipOverlay);
		overlayManager.remove(toggleOverlay);
		loginBanner.remove();
		spriteOverrides.uninstall();
		if (navButton != null)
		{
			panel.stop();
			clientToolbar.removeNavigation(navButton);
			navButton = null;
		}
		// Put the original English back and drop per-session state, so nothing stays translated
		// while the plugin is off and a re-enable starts clean.
		clientThread.invoke(() ->
		{
			dialogueHandler.restore();
			interfaceTranslator.restore();
			overheadHandler.clear();
			chatHandler.goEnglish();
			dialogueHandler.reset();
			interfaceTranslator.reset();
			chatHandler.clear();
		});
		missingUploader.stop();
		missingCollector.stop();
		stopMacUiFontSweep();
		announced = false;
		noticeDone = false;
		noticeDeadline = 0;
		log.info("OSRSCN stopped");
	}

	@Subscribe
	public void onClientTick(ClientTick t)
	{
		if (!announced && store.isLoaded())
		{
			announced = true;
			chat("就绪 " + store.size() + " 条");
			// Pre-warm every translated character's glyph so its first appearance never flashes English
			// while the sprite uploads (the dominant remaining flash cause). Drained a few per tick below.
			glyph.beginPrewarm(store.chineseCodepoints());
		}
		if (glyph.prewarmPending())
		{
			glyph.prewarmStep(PREWARM_CODEPOINTS_PER_TICK);
		}
		if (noticeDeadline > 0)
		{
			tryLoginNotice();
		}
		if (toggle.isChineseEnabled())
		{
			dialogueHandler.translateDialogues();
			overheadHandler.tick();
			chatHandler.tick();
			// Scan every client tick so newly opened interfaces spend less time flashing English.
			// If this ever costs too much, switch to dirty/adaptive scanning here.
			interfaceTranslator.translateOpen();
		}
	}

	@Subscribe
	public void onGameTick(net.runelite.api.events.GameTick t)
	{
		// Slow lane for big miss-heavy lists (world switcher): translated once per game tick instead of
		// the 50x/s client-tick scan, whose repeated lookup misses over hundreds of rows tanked FPS.
		if (toggle.isChineseEnabled())
		{
			interfaceTranslator.translateSlowGroups();
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		switch (event.getGameState())
		{
			case LOGIN_SCREEN:
				chatHandler.clear();
				// only a real logout re-arms the notice: a world hop or a region load goes back to
				// LOGGED_IN without passing through here, so neither re-prints it.
				noticeDone = false;
				noticeDeadline = 0;
				break;
			case LOGGED_IN:
				armLoginNotice();
				break;
			default:
				break;
		}
	}

	/**
	 * Queue the once-per-login origin notice. In English mode nothing is printed and nothing is queued:
	 * the toggle means "keep Chinese out of the game UI", and the same text stays in the side panel.
	 */
	private void armLoginNotice()
	{
		if (noticeDone)
		{
			return;
		}
		noticeDone = true;
		if (config.loginNotice() && toggle.isChineseEnabled())
		{
			noticeDeadline = System.currentTimeMillis() + NOTICE_TIMEOUT_MS;
		}
	}

	/**
	 * Print the notice once its glyphs are uploaded. Glyph sprites go up a cycle after registration, so
	 * right after login toImgTags returns null for a character that is not ready; retry on the next tick
	 * like the chat/interface handlers do, and give up at the deadline so it can never retry forever.
	 */
	private void tryLoginNotice()
	{
		int rgb = client.getVarbitValue(net.runelite.api.gameval.VarbitID.CHATBOX_TRANSPARENCY) != 0
				? NOTICE_RGB_TRANSPARENT
				: NOTICE_RGB_OPAQUE;
		String zh = "<col=" + String.format("%06x", rgb) + ">" + versionLabel()
				+ " 永久免费，只在 RuneLite 插件库发布</col>";
		String msg = glyph.toImgTags(zh, rgb);
		if (msg != null)
		{
			client.addChatMessage(ChatMessageType.CONSOLE, "", "OSRSCN: " + msg, null);
			noticeDeadline = 0;
		}
		else if (System.currentTimeMillis() > noticeDeadline)
		{
			noticeDeadline = 0;
		}
	}

	/**
	 * Version of the running build, read from the Plugin Hub manifest so it always matches the installed
	 * release with no constant to bump. Null when loaded from source (dev client), which has no hub
	 * manifest, or on clients that predate the API.
	 */
	public static String version()
	{
		try
		{
			PluginHubManifest.DisplayData data = ExternalPluginManager.getDisplayData(OsrscnPlugin.class);
			if (data != null && data.getVersion() != null && !data.getVersion().isEmpty())
			{
				return data.getVersion();
			}
		}
		catch (Throwable ignored)
		{
			// no manifest available
		}
		return null;
	}

	/** Short version label for user-facing text. */
	public static String versionLabel()
	{
		String v = version();
		return v == null ? "开发版" : v;
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded event)
	{
		// Translate the moment an interface is built - before its first frame is drawn - so it does not
		// flash English for a tick until the per-tick scan catches it. The onClientTick scan stays as the
		// backstop for interfaces whose text is populated later by client scripts. The scan self-scopes
		// and skips already-translated widgets, so the extra calls on open are cheap.
		if (toggle.isChineseEnabled())
		{
			interfaceTranslator.translateOpen();
		}
	}

	@Subscribe
	public void onScriptPreFired(ScriptPreFired event)
	{
		if (ChatHandler.isChatBuildScript(event.getScriptId()))
		{
			chatHandler.beginChatBuild();
		}
	}

	@Subscribe
	public void onScriptPostFired(ScriptPostFired event)
	{
		if (ChatHandler.isChatBuildScript(event.getScriptId()))
		{
			chatHandler.finishChatBuild();
		}
		// Some panels write their English text from a client script when opened / switched to / updated.
		// Translate the affected surface the instant that script finishes (before the frame draws) so it
		// does not flash English until the next per-tick scan. Which scripts map to which surface/targets
		// lives in SurfaceRegistry; this is just the dispatch. One-shot per fire, so hover hit-test cells
		// are untouched (a per-frame redraw of the account summary previously broke its mouseover).
		// NOTE: there is no combat-achievement overlay. The CA task list (CaTasks, group 715) is skipped by
		// the per-frame pass only (SurfaceRegistry: perFrameExcluded, a big scrollable list) and is kept
		// fresh by the client-tick scan; the CA boss-detail page title (CaBoss.FRAME) also has a script
		// hook (script 4835) and a per-game-tick backstop in InterfaceTranslator.
		if (!toggle.isChineseEnabled())
		{
			return;
		}
		interfaceTranslator.translateForScript(event.getScriptId());
	}

	@Subscribe
	public void onScriptCallbackEvent(ScriptCallbackEvent event)
	{
		if ("chatMessageBuilding".equals(event.getEventName()))
		{
			chatHandler.captureChatLine(client.getIntStack(), client.getIntStackSize());
		}
	}

	@Subscribe
	public void onBeforeRender(BeforeRender event)
	{
		// spell tooltip and other per-frame-rewritten widgets must be re-translated after their
		// client scripts run each frame, or our text is overwritten before it is drawn.
		if (toggle.isChineseEnabled())
		{
			interfaceTranslator.translateRedraw();
			chatHandler.refreshNativeColors();
			chatHandler.refreshSplitBroadcast();
			// Menu hover is drawn per frame by the client; match that cadence while still retrying
			// not-yet-uploaded glyphs without reopening the menu.
			if (config.translateMenus())
			{
				menuTranslator.retranslateOpenMenu();
			}
		}
	}

	@Subscribe
	public void onMenuOpened(MenuOpened event)
	{
		if (toggle.isChineseEnabled() && config.translateMenus())
		{
			menuTranslator.handleMenuOpened(event);
		}
	}

	// run before other plugins so they see the original English option/target (e.g. the core Examine
	// plugin needs "Examine" to show vendor/GE prices). The game executes by opcode, so this is invisible.
	@Subscribe(priority = 1)
	public void onMenuOptionClicked(net.runelite.api.events.MenuOptionClicked event)
	{
		if (toggle.isChineseEnabled() && config.translateMenus())
		{
			menuTranslator.restoreForClick(event.getMenuEntry());
		}
	}

	@Subscribe
	public void onChatMessage(net.runelite.api.events.ChatMessage event)
	{
		// Always forward: in English mode the handler only tracks game messages, so a later
		// switch to Chinese can translate lines that arrived while the toggle was off.
		chatHandler.handle(event);
	}

	@Subscribe
	public void onOverheadTextChanged(net.runelite.api.events.OverheadTextChanged event)
	{
		if (toggle.isChineseEnabled())
		{
			overheadHandler.handle(event);
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!OsrscnConfig.GROUP.equals(event.getGroup()))
		{
			return;
		}
		String key = event.getKey();
		if ("aiBackend".equals(key) || "ollamaModel".equals(key) || "apiModel".equals(key)
				|| "ollamaUrl".equals(key) || "apiUrl".equals(key) || "apiKey".equals(key))
		{
			// Synchronous invalidation retains rapid model round trips before the next lookup.
			aiTranslator.configurationChanged();
		}
		if ("apiExtraHeaders".equals(key))
		{
			// Headers are not part of the cache/model identity: keep the cache, just re-parse the
			// snapshot and drop any backoff the old headers may have caused.
			aiTranslator.requestHeadersChanged();
		}
		if ("playerChatMode".equals(key) || "groupChatMode".equals(key))
		{
			// ConfigChanged is synchronous on its caller's thread. Record every transition now,
			// including reset (null newValue), so OFF -> ON cannot outrun client-thread cleanup.
			chatHandler.playerChatModeChanged(key);
			clientThread.invoke(chatHandler::discardRevokedPlayerMessages);
			return;
		}
		if (key != null && key.startsWith("panel"))
		{
			return; // panel UI state (collapse / show-English): not a translation setting
		}
		panel.onConfigChanged(); // show/hide the debug section
		// Picking an API provider preset auto-fills the API address (still user-editable afterwards).
		if ("aiProvider".equals(key) && config.aiProvider() != AiProvider.CUSTOM)
		{
			configManager.setConfiguration(OsrscnConfig.GROUP, "apiUrl", config.aiProvider().getUrl());
		}
		// "测试连接" is a checkbox acting as a button: tick -> reset to off, run the connection test, pop the result.
		if ("testConnection".equals(key) && config.testConnection())
		{
			configManager.setConfiguration(OsrscnConfig.GROUP, "testConnection", false);
			aiTranslator.testConnection((ok, msg) -> javax.swing.SwingUtilities.invokeLater(() ->
					javax.swing.JOptionPane.showMessageDialog(null, msg, "OSRSCN AI 连接测试",
							ok ? javax.swing.JOptionPane.INFORMATION_MESSAGE : javax.swing.JOptionPane.WARNING_MESSAGE)));
		}
		// Explicit consent gate for the voluntary missing-word upload: turning the toggle on pops a
		// dialog spelling out what is sent; declining flips it straight back off. Accepting also turns
		// on the collector (uploading without collecting would silently do nothing).
		if ("uploadMissing".equals(key) && config.uploadMissing())
		{
			javax.swing.SwingUtilities.invokeLater(() ->
			{
				int choice = javax.swing.JOptionPane.showConfirmDialog(null,
						"开启后，插件会定期把缺词文件里通过本地检查的记录自动发送给汉化组，\n"
								+ "存入汉化组的私有数据仓库，用于补全翻译。\n"
								+ "每条记录包含：游戏英文原文、文本类别、来源标记（如对话 NPC 名、界面类型），\n"
								+ "另附匿名安装 ID；和所有联网请求一样，接收方能看到你的 IP 地址。\n"
								+ "不含玩家聊天、不含账号信息；你和附近玩家的名字会替换成 [player name]，\n"
								+ "带其他玩家名字的已知句式（如排名、交易对象）只留在本机。\n"
								+ "随时可以关闭此开关。\n\n"
								+ "确定开启吗？（会同时开启「帮忙补全汉化」收集开关）",
						"自动上传缺词", javax.swing.JOptionPane.OK_CANCEL_OPTION);
				if (choice == javax.swing.JOptionPane.OK_OPTION)
				{
					configManager.setConfiguration(OsrscnConfig.GROUP, "collectMissing", true);
				}
				else
				{
					configManager.setConfiguration(OsrscnConfig.GROUP, "uploadMissing", false);
				}
			});
		}
		// Only re-render when a setting that changes glyph output changed. Other settings
		// (AI params, toggles, data URL) take effect on the next translation without dropping
		// the whole glyph cache and re-walking every interface.
		if ("fontPath".equals(key) || "mainFontSize".equals(key))
		{
			glyph.reloadFont();
			// reset() now reverts 860 widgets, so it must run on the client thread (this event fires on the EDT)
			clientThread.invoke(() ->
			{
				dialogueHandler.reset();
				interfaceTranslator.reset();
			});
			// reloadFont cleared the glyph cache: re-warm so the new font/size doesn't flash on first use.
			if (store.isLoaded())
			{
				glyph.beginPrewarm(store.chineseCodepoints());
			}
		}
		// Turning the new-style skill guide translation off must actively hand the page back to the client,
		// or the last laid-out Chinese stays frozen on screen with no pass left to clean it up.
		if ("skillGuideOverlay".equals(key) && !config.skillGuideOverlay())
		{
			clientThread.invoke(interfaceTranslator::revertSkillGuide);
		}
	}

	/** Side panel is always available; the debug section inside it is gated on the config flag. */
	private void addPanel()
	{
		navButton = NavigationButton.builder()
				.tooltip("OSRS 汉化")
				.icon(navIcon())
				.priority(7)
				.panel(panel)
				.build();
		clientToolbar.addNavigation(navButton);
		panel.start();
	}

	private BufferedImage navIcon()
	{
		BufferedImage img = new BufferedImage(24, 24, BufferedImage.TYPE_INT_ARGB);
		java.awt.Graphics2D g = img.createGraphics();
		g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,
				java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		g.setColor(java.awt.Color.WHITE);
		g.setFont(new java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.BOLD, 20));
		java.awt.FontMetrics fm = g.getFontMetrics();
		String s = "中";
		g.drawString(s, (24 - fm.stringWidth(s)) / 2, (24 - fm.getHeight()) / 2 + fm.getAscent());
		g.dispose();
		return img;
	}

	private void chat(String zh)
	{
		// glyphs register a cycle late, so toImgTags is null on first use; retry until ready
		clientThread.invokeLater(() ->
		{
			String msg = glyph.toImgTags(zh, 0xffff00);
			if (msg == null)
			{
				return false; // not ready yet, retry next cycle
			}
			// CONSOLE (not GAMEMESSAGE): a local notice that other plugins' chat parsers ignore, so our
			// "ready" line can't trip e.g. the Loot Tracker trying to parse it as a drop message.
			client.addChatMessage(ChatMessageType.CONSOLE, "", "OSRSCN: " + msg, null);
			return true;
		});
	}
}
