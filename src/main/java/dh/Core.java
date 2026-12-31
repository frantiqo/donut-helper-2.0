package dh;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.*;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.TooltipFlag;

import java.io.*;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.net.ssl.SSLSocketFactory;

public class Core implements ClientModInitializer {
    public static class Buy { String item; int n; double each; Buy(String i, int n, double e) { item = i; this.n = n; each = e; } }
    public static class Flip { String item, day; int n; double buy, sell; }
    public static class Cfg {
        String apiKey = "", ordersKey = "", twitch = "", keyword = "!join", ignore = "";
        double payLimit = 10_000_000, buyLimit = 10_000_000, popupLimit = 1_000_000;
        int minSales = 3, hudX = 6, hudY = 6, eventX = 6, eventY = 90, hudScale = 100, opacity = 90;
        boolean hud = true, showBalance = true, showFlip = true, showCraft = true, showOrder = true, showEvents = true, seeThrough = false;
        String accent = "22D3EE", bg = "0B1224", text = "E2E8F0", plus = "4ADE80", minus = "FF5C6C";
        String day = ""; double startMoney, nowMoney;
        List<Buy> buys = new ArrayList<>();
        List<Flip> flips = new ArrayList<>();
    }
    static final Gson GSON = new Gson();
    static final Path DIR = FabricLoader.getInstance().getConfigDir();
    static final Path FILE = DIR.resolve("donuthelper.json");
    static Cfg cfg = new Cfg();
    static final ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r); t.setDaemon(true); return t; });
    static final Set<String> entrants = ConcurrentHashMap.newKeySet();
    static volatile boolean raffleOpen;
    static volatile long auctionEnd, lastScan, lastLocal;
    static volatile String auctionItem = "", topBidder = "";
    static volatile double topBid, auctionValue;
    static volatile String popupText = "", player;
    static volatile long popupUntil;
    static volatile Socket twitchSocket;
    static Market market;
    static boolean bypass;
    static net.minecraft.client.gui.screens.Screen nextScreen;
    private MouseButtonEvent pendingClick; private AbstractContainerScreen<?> pendingScreen;
    private double pendingPrice; private String lastMsg = ""; private long lastMsgAt;

    @Override
    public void onInitializeClient() {
        boolean ok = true;
        try { if (Files.exists(FILE)) cfg = GSON.fromJson(Files.readString(FILE), Cfg.class); }
        catch (Exception e) { ok = false; System.err.println("donuthelper config: " + e); }
        if (ok) save();
        market = new Market(DIR.resolve("donuthelper-history.json"));
        pool.scheduleWithFixedDelay(market::scan, 5, 30, TimeUnit.SECONDS);
        pool.scheduleWithFixedDelay(this::money, 10, 30, TimeUnit.SECONDS);

        KeyMapping menu = KeyMappingHelper.registerKeyMapping(new KeyMapping("Donut menu",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_O, KeyMapping.Category.MISC));
        KeyMapping hud = KeyMappingHelper.registerKeyMapping(new KeyMapping("Donut HUD on/off",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_H, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player != null) player = mc.player.getName().getString();
            if (nextScreen != null) { mc.gui.setScreen(nextScreen); nextScreen = null; }
            while (menu.consumeClick()) mc.gui.setScreen(new Menu());
            while (hud.consumeClick()) { cfg.hud = !cfg.hud; save(); }
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("donuthelper", "hud"), (g, dt) -> Hud.draw(g));

        ClientSendMessageEvents.ALLOW_COMMAND.register(cmd -> {
            String[] p = cmd.trim().split("\\s+");
            if (bypass || p.length < 3 || !p[0].equalsIgnoreCase("pay")) return true;
            double v = parse(p[2]);
            if (v >= 0 && v < cfg.payLimit && !p[2].toLowerCase().endsWith("b")) return true;
            nextScreen = new Confirm("Send " + p[2] + " to " + p[1] + "?", () -> {
                var mc = Minecraft.getInstance();
                bypass = true;
                try { mc.player.connection.sendCommand(cmd); } finally { bypass = false; }
            });
            return false;
        });

        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> chat(msg.getString().replaceAll("§.", "")));
        ClientReceiveMessageEvents.CHAT.register((msg, signed, sender, params, time) -> {
            if (sender != null) viewer(sender.name(), msg.getString());
        });

        ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> {
            if (!(screen instanceof AbstractContainerScreen<?> cs)) return;
            String title = screen.getTitle().getString().toLowerCase(Locale.ROOT);
            boolean confirm = title.contains("confirm");
            if (!confirm && !title.contains("auction")) return;
            pendingClick = null;
            ScreenMouseEvents.allowMouseClick(screen).register((s, e) -> {
                if (pendingClick != null && pendingScreen == cs) {
                    int cx = cs.width / 2, cy = cs.height / 2;
                    boolean yes = e.x() >= cx - 90 && e.x() < cx - 10, no = e.x() >= cx + 10 && e.x() < cx + 90;
                    if (e.y() >= cy + 4 && e.y() < cy + 24 && (yes || no)) {
                        var click = pendingClick; pendingClick = null;
                        if (yes) {
                            // cena pod kurzorem se mezitím nesmí změnit
                            if (price(mc, cs, confirm) == pendingPrice) cs.mouseClicked(click, false);
                            else popup("Item changed, purchase cancelled");
                        }
                    }
                    return false;
                }
                double max = price(mc, cs, confirm);
                if (max < cfg.buyLimit) return true;
                pendingClick = e; pendingScreen = cs; pendingPrice = max;
                return false;
            });
            ScreenKeyboardEvents.allowKeyPress(screen).register((s, e) -> {
                if (e.key() == InputConstants.KEY_ESCAPE) { pendingClick = null; return true; }
                return pendingClick == null && price(mc, cs, confirm) < cfg.buyLimit;
            });
            ScreenEvents.afterExtract(screen).register((s, g, mx, my, delta) -> {
                if (pendingClick == null || pendingScreen != cs) return;
                Confirm.box(g, cs.width / 2, cs.height / 2, "Buy for " + fmt(pendingPrice) + "?");
            });
        });
    }

    static double price(Minecraft mc, AbstractContainerScreen<?> cs, boolean confirm) {
        if (cs.hoveredSlot == null) return 0;
        double max = 0;
        for (var slot : confirm ? cs.getMenu().slots : List.of(cs.hoveredSlot)) {
            if (slot.container == mc.player.getInventory() || !slot.hasItem()) continue;
            for (Component line : slot.getItem().getTooltipLines(Item.TooltipContext.EMPTY, null, TooltipFlag.NORMAL)) {
                Matcher m = Pattern.compile(MONEY).matcher(line.getString());
                while (m.find()) max = Math.max(max, parse(m.group(1)));
            }
        }
        return max;
    }

    static final String MONEY = "\\$ ?([\\d.,]+[KMBTkmbt]?)";

    static Matcher match(String re, String s) {
        Matcher m = Pattern.compile(re.replace("$A", MONEY)).matcher(s);
        return m.find() ? m : null;
    }

    static void move(double delta) {
        if (cfg.day.isEmpty()) return;
        cfg.nowMoney += delta; lastLocal = System.currentTimeMillis(); save();
    }

    static void balance(double m) {
        String today = LocalDate.now().toString();
        if (!today.equals(cfg.day)) { cfg.day = today; cfg.startMoney = m; }
        cfg.nowMoney = m; save();
    }

    void chat(String raw) {
        String s = raw.replaceFirst("^[^A-Za-z0-9_$+.]+", "").trim();
        long now = System.currentTimeMillis();
        if (s.equals(lastMsg) && now - lastMsgAt < 300) return;
        lastMsg = s; lastMsgAt = now;
        Matcher m;
        if ((m = match("^You have $A", s)) != null) { lastLocal = now; balance(parse(m.group(1))); }
        else if ((m = match("^You were paid $A by (\\S+)", s)) != null) incoming(m.group(2), parse(m.group(1)));
        else if ((m = match("^(\\.?\\w+) paid you $A", s)) != null) incoming(m.group(1), parse(m.group(2)));
        else if ((m = match("^You paid \\S+ $A", s)) != null) move(-parse(m.group(1)));
        else if ((m = match("^You bought (\\d+) (.+?) for $A", s)) != null) {
            int n = Math.max(1, Integer.parseInt(m.group(1)));
            double total = parse(m.group(3));
            cfg.buys.add(new Buy(m.group(2), n, total / n)); move(-total); save();
        } else if ((m = match("^\\.?\\w+ bought your (?:(\\d+)x? )?(.+?) for $A", s)) != null) {
            double total = parse(m.group(3));
            move(total);
            sold(m.group(2), m.group(1) == null ? 1 : Integer.parseInt(m.group(1)), total);
        } else if ((m = match("^\\+?$A$", s)) != null) move(parse(m.group(1)));
        viewer(null, s);
    }

    static void incoming(String who, double v) {
        move(v);
        if (v >= cfg.popupLimit) popup(who + " paid you " + fmt(v));
    }

    static String norm(String item) { return item.toLowerCase(Locale.ROOT).replaceAll("s$", ""); }

    static void sold(String item, int sold, double total) {
        int left = sold;
        double cost = 0;
        for (Iterator<Buy> it = cfg.buys.iterator(); it.hasNext() && left > 0; ) {
            Buy b = it.next();
            if (!norm(b.item).equals(norm(item))) continue;
            int take = Math.min(left, b.n);
            cost += take * b.each; b.n -= take; left -= take;
            if (b.n == 0) it.remove();
        }
        if (left < sold) {
            Flip f = new Flip();
            f.item = item; f.n = sold - left; f.buy = cost; f.sell = total / sold * f.n; f.day = LocalDate.now().toString();
            cfg.flips.add(0, f);
        }
        save();
    }

    /** !join a !bid z Twitche nebo z herního chatu */
    static synchronized void viewer(String name, String text) {
        if (name == null) {
            Matcher m = Pattern.compile("(\\.?\\w{3,16})\\s*[:>»]\\s*(!.+)$").matcher(text);
            if (!m.find()) return;
            name = m.group(1); text = m.group(2);
        }
        text = text.trim();
        if (raffleOpen && text.equalsIgnoreCase(cfg.keyword)) entrants.add(name);
        if (System.currentTimeMillis() < auctionEnd && text.toLowerCase(Locale.ROOT).startsWith("!bid ")) {
            double v = parse(text.substring(5).trim());
            if (v > topBid) { topBid = v; topBidder = name; }
        }
    }

    static void popup(String s) { popupText = s; popupUntil = System.currentTimeMillis() + 5000; }
    static synchronized void save() {
        try { Files.writeString(FILE, GSON.toJson(cfg)); } catch (Exception e) { System.err.println("donuthelper save: " + e); }
    }

    static double parse(String s) {
        try {
            s = s.toLowerCase(Locale.ROOT).replace(",", "").replace("$", "");
            int i = "kmbt".indexOf(s.charAt(s.length() - 1));
            if (i >= 0) s = s.substring(0, s.length() - 1);
            return Double.parseDouble(s) * Math.pow(1000, i + 1);
        } catch (Exception e) { return -1; }
    }

    static String fmt(double v) {
        if (v >= 1e9) return String.format("$%.2fB", v / 1e9);
        if (v >= 1e6) return String.format("$%.2fM", v / 1e6);
        if (v >= 1e3) return String.format("$%.1fK", v / 1e3);
        return String.format("$%.1f", v);
    }

    static JsonObject get(String url, String key) {
        try {
            var req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + key).build();
            var res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) throw new IOException("API " + res.statusCode());
            return JsonParser.parseString(res.body()).getAsJsonObject();
        } catch (Exception e) { throw new RuntimeException(e.getMessage()); }
    }

    void money() {
        try {
            if (player == null || cfg.apiKey.isBlank()) return;
            double m = get("https://api.donutsmp.net/v1/stats/" + player, cfg.apiKey)
                    .getAsJsonObject("result").get("money").getAsDouble();
            if (System.currentTimeMillis() - lastLocal > 90_000 || cfg.day.isEmpty()) balance(m);
        } catch (Exception e) { System.err.println("donuthelper stats: " + e.getMessage()); }
    }

    // anonymní čtení Twitch chatu, nic neposílá
    static void twitch() {
        String channel = cfg.twitch.trim().toLowerCase(Locale.ROOT);
        if (channel.isEmpty() || (twitchSocket != null && !twitchSocket.isClosed())) return;
        Thread t = new Thread(() -> {
            try (Socket s = SSLSocketFactory.getDefault().createSocket("irc.chat.twitch.tv", 6697)) {
                twitchSocket = s;
                var out = new PrintStream(s.getOutputStream(), true, StandardCharsets.UTF_8);
                var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                out.print("NICK justinfan12345\r\nJOIN #" + channel + "\r\n"); out.flush();
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.startsWith("PING")) { out.print("PONG :tmi.twitch.tv\r\n"); out.flush(); }
                    Matcher m = Pattern.compile("^:(\\w+)!\\S+ PRIVMSG #\\S+ :(.*)$").matcher(line);
                    if (m.find()) viewer(m.group(1), m.group(2));
                }
            } catch (Exception e) { popup("Twitch: " + e.getMessage()); }
        });
        t.setDaemon(true); t.start();
    }
}
