package dev.donutprofit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class DonutProfit implements ClientModInitializer {
    private static final String AMT = "\\$\\s?(?<amount>[\\d,]+(?:\\.\\d+)?\\s?[KMBTkmbt]?)";

    /** Saved to config/donutprofit.json. Patterns must match the whole line. */
    static class Data {
        List<String> received = new ArrayList<>(List.of("^\\.?\\w{3,16} paid you " + AMT + "\\.?$"));
        List<String> spent = new ArrayList<>(List.of(
                "^You paid \\.?\\w{3,16} " + AMT + "\\.?$",
                "^You bought .+ for " + AMT + "\\.?$"));
        List<String> sales = new ArrayList<>(List.of(
                "^\\+\\s?" + AMT + "$",
                "^You sold .+ for " + AMT + "\\.?$",
                "^\\.?\\w{3,16} bought your .+ for " + AMT + "\\.?$"));
        double in, out, sold;
        long ticks;
        boolean hud = true;
    }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("donutprofit.json");
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private Data data = new Data();
    private boolean canSave = true;
    private String lastOverlay = "";
    private long lastOverlayTime;

    @Override
    public void onInitializeClient() {
        load();
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> onMessage(msg.getString(), overlay));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.player != null && onDonut()) {
                data.ticks++;
                if (data.ticks % 1200 == 0) save();
            }
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> save());
        HudRenderCallback.EVENT.register((g, delta) -> render(g));
        registerCommands();
    }

    private boolean onDonut() {
        var server = Minecraft.getInstance().getCurrentServer();
        return server != null && server.ip.toLowerCase(Locale.ROOT).contains("donutsmp");
    }

    private void onMessage(String raw, boolean overlay) {
        if (!onDonut()) return;
        String line = raw.replaceAll("§.", "").trim();
        if (line.contains("$")) {
            recent.addLast((overlay ? "[actionbar] " : "[chat] ") + line);
            if (recent.size() > 10) recent.removeFirst();
        }
        // The action bar resends the same text, so ignore quick repeats.
        if (overlay) {
            long now = System.currentTimeMillis();
            boolean repeat = line.equals(lastOverlay) && now - lastOverlayTime < 3000;
            lastOverlay = line;
            lastOverlayTime = now;
            if (repeat) return;
        }
        Double v;
        if ((v = match(data.received, line)) != null) data.in += v;
        else if ((v = match(data.spent, line)) != null) data.out += v;
        else if ((v = match(data.sales, line)) != null) data.sold += v;
        else return;
        save();
    }

    private static Double match(List<String> patterns, String line) {
        for (String p : patterns) {
            Matcher m = Pattern.compile(p).matcher(line);
            if (m.matches()) return parse(m.group("amount"));
        }
        return null;
    }

    static Double parse(String text) {
        String s = text.replaceAll("[,\\s$]", "").toUpperCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        long mult = switch (s.charAt(s.length() - 1)) {
            case 'K' -> 1_000L;
            case 'M' -> 1_000_000L;
            case 'B' -> 1_000_000_000L;
            case 'T' -> 1_000_000_000_000L;
            default -> 1L;
        };
        if (mult > 1) s = s.substring(0, s.length() - 1);
        try {
            return new BigDecimal(s).doubleValue() * mult;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String money(double v) {
        String sign = v < 0 ? "-$" : "$";
        double a = Math.abs(v);
        String[] units = {"", "K", "M", "B", "T"};
        int i = 0;
        while (a >= 1000 && i < units.length - 1) { a /= 1000; i++; }
        return sign + String.format(Locale.ROOT, i == 0 ? "%.0f" : "%.2f", a) + units[i];
    }

    private double profit() { return data.in + data.sold - data.out; }

    private void render(GuiGraphics g) {
        Minecraft mc = Minecraft.getInstance();
        if (!data.hud || mc.options.hideGui || !onDonut()) return;
        long secs = data.ticks / 20;
        double perHour = secs < 60 ? 0 : profit() * 3600 / secs;
        String[] lines = {
                "Profit: " + money(profit()),
                "Per hour: " + (secs < 60 ? "..." : money(perHour)),
                "Sales: " + money(data.sold),
                "Received: " + money(data.in),
                "Spent: " + money(data.out),
                String.format("Time: %d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60)
        };
        g.fill(4, 4, 124, 10 + lines.length * 11, 0x90000000);
        for (int i = 0; i < lines.length; i++) {
            int color = i == 0 ? (profit() >= 0 ? 0xFF55FF55 : 0xFFFF5555) : 0xFFFFFFFF;
            g.drawString(mc.font, lines[i], 8, 8 + i * 11, color, true);
        }
    }

    private void say(FabricClientCommandSource src, String text) {
        src.sendFeedback(Component.literal("[DonutProfit] " + text));
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("dp")
                .then(literal("reset").executes(c -> {
                    data.in = data.out = data.sold = 0;
                    data.ticks = 0;
                    save();
                    say(c.getSource(), "Stats reset.");
                    return 1;
                }))
                .then(literal("hud").executes(c -> {
                    data.hud = !data.hud;
                    save();
                    say(c.getSource(), "HUD " + (data.hud ? "on" : "off"));
                    return 1;
                }))
                .then(literal("lines").executes(c -> {
                    if (recent.isEmpty()) say(c.getSource(), "No money messages seen yet.");
                    recent.forEach(l -> say(c.getSource(), l));
                    return 1;
                }))
                .then(literal("add").then(argument("amount", StringArgumentType.word())
                        .executes(c -> manual(c.getSource(), StringArgumentType.getString(c, "amount"), true))))
                .then(literal("spend").then(argument("amount", StringArgumentType.word())
                        .executes(c -> manual(c.getSource(), StringArgumentType.getString(c, "amount"), false))))));
    }

    private int manual(FabricClientCommandSource src, String text, boolean gain) {
        Double v = parse(text);
        if (v == null) {
            say(src, "Use an amount like 500, 25K or 1.5M");
            return 0;
        }
        if (gain) data.in += v; else data.out += v;
        save();
        say(src, "Profit is now " + money(profit()));
        return 1;
    }

    private void load() {
        if (!Files.exists(file)) { save(); return; }
        try {
            Data loaded = gson.fromJson(Files.readString(file), Data.class);
            if (loaded != null) data = loaded;
        } catch (Exception e) {
            canSave = false; // keep a broken file so it can be fixed by hand
            System.err.println("[DonutProfit] Could not read config: " + e.getMessage());
        }
    }

    private void save() {
        if (!canSave) return;
        try {
            Files.writeString(file, gson.toJson(data));
        } catch (IOException e) {
            System.err.println("[DonutProfit] Could not save: " + e.getMessage());
        }
    }
}
