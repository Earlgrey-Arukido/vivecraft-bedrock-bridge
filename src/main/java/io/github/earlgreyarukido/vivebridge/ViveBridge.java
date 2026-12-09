package io.github.earlgreyarukido.vivebridge;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.EulerAngle;
import org.bukkit.util.Vector;

import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.connection.GeyserConnection;
import org.geysermc.geyser.api.entity.property.GeyserEntityProperty;
import org.geysermc.geyser.api.entity.property.type.GeyserFloatEntityProperty;
import org.geysermc.geyser.api.entity.type.GeyserEntity;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * VivecraftBedrockBridge (v0.5.2)
 *
 * Vivecraft (Java VR) プレイヤーのポーズを Vivecraft Spigot Extension (VSE) の
 * メタデータ経由で読み取り、追従する防具立て（マネキン）に反映するプラグイン。
 *
 * 目的: Geyser 経由で統合版 (Bedrock) プレイヤーにも VR の動きが見えるようにすること。
 * 統合版側では Geyser 拡張がマネキンをカスタムエンティティ
 * (vivecraftbedrockbridge:vr_avatar) へ差し替え、プラグインが Geyser API 経由で
 * エンティティプロパティ (vb_*) へ毎 tick ポーズ角度を送り、リソースパックの
 * アニメーションが骨回転として描画する (v0.5.0)。
 * 詳細は docs/PROJECT.md を参照。
 *
 * Phase 1: VSE メタデータからポーズが取得できることの実証 (debug ログ)
 * Phase 2: マネキンの追従と頭・腕・脚ポーズの反映
 * Stage 2: 拡張による定義差し替え (v0.4.0) とプロパティ駆動ポーズ (v0.5.0)
 *
 * VSE メタデータ仕様 (VSE ソース org.vivecraft.util.MetadataHelper より):
 *   部位キー: head / righthand / lefthand / waist / rightfoot / leftfoot /
 *             rightknee / leftknee / rightelbow / leftelbow
 *             (手足・腰などは Vivecraft の FBT モードに応じて有効になる)
 *   各部位: "<key>.pos" -> Location (向き付き), "<key>.dir" -> Vector,
 *           "<key>.rot" -> float[]{w, x, y, z} (クォータニオン)
 *   その他: "seated" -> boolean, "height" -> float, "lefthanded" -> boolean
 */
public class ViveBridge extends JavaPlugin implements Listener {

    private static final String VSE_PLUGIN_NAME = "Vivecraft-Spigot-Extension";

    private final Map<UUID, ArmorStand> mannequins = new HashMap<>();
    // 非VR状態が連続した経過 tick 数 (オーナー UUID -> tick)。v0.5.2 の
    // マネキン削除ヒステリシス用カウンタで、VR 復帰時にリセットされる
    private final Map<UUID, Integer> vrAbsentTicks = new HashMap<>();
    private final Map<UUID, Float> bodyYawLag = new HashMap<>();
    private org.bukkit.scheduler.BukkitTask tickTask = null;
    private int tickCounter = 0;

    // Floodgate API への反射アクセス (コンパイル依存を持たないための疎結合)
    private java.lang.reflect.Method floodgateIsPlayerMethod = null;
    private Object floodgateApiHolder = null;
    private long lastFloodgateAttemptTick = -1000L;

    // 装備ミラーリング用: オーナー UUID -> 最後にマネキンへ適用した装備スナップショット
    // [helmet, chestplate, leggings, boots, mainHand, offHand]
    private final Map<UUID, ItemStack[]> lastMirroredEquipment = new HashMap<>();
    // オーナー UUID -> 兜が空のときに使う本人のプレイヤーヘッド (生成時にキャッシュ)
    private final Map<UUID, ItemStack> mannequinHeadItems = new HashMap<>();

    // Geyser ポーズ連携 (v0.5.0): 拡張が登録した float プロパティのハンドル。
    // 差し替え済みエンティティの definition().properties() から実行時に解決する
    // (GeyserApi 自体にはプロパティ参照 API がないため、この経路が公開 API での唯一の取得方法)。
    private GeyserFloatEntityProperty[] geyserPoseHandles = null;
    private final Set<UUID> geyserPoseActiveStands = new HashSet<>();
    private long lastGeyserLinkWarnTick = -10000L;

    /** 拡張の PROPERTY_NAMES と同順のプロパティ名 (29個)。 */
    private static final String[] POSE_PROPERTY_NAMES = {
            "vb_head_x", "vb_head_y", "vb_head_z",
            "vb_torso_x", "vb_torso_y",
            "vb_rarm_x", "vb_rarm_y", "vb_rarm_z",
            "vb_rfore_x", "vb_rfore_y", "vb_rfore_z",
            "vb_larm_x", "vb_larm_y", "vb_larm_z",
            "vb_lfore_x", "vb_lfore_y", "vb_lfore_z",
            "vb_rleg_x", "vb_rleg_y", "vb_rleg_z",
            "vb_rshin_x", "vb_rshin_y", "vb_rshin_z",
            "vb_lleg_x", "vb_lleg_y", "vb_lleg_z",
            "vb_lshin_x", "vb_lshin_y", "vb_lshin_z"
    };
    private static final String POSE_PROPERTY_NAMESPACE = "vivecraftbedrockbridge";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Plugin vse = Bukkit.getPluginManager().getPlugin(VSE_PLUGIN_NAME);
        if (vse == null) {
            getLogger().warning(VSE_PLUGIN_NAME + " が見つかりません。VRポーズは取得できませんが、プラグインは待機状態で起動します。");
        } else {
            getLogger().info(VSE_PLUGIN_NAME + " " + vse.getDescription().getVersion() + " を検出しました。");
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        scheduleTickTask();
        // 前回終了時の残存エントリを消すため、起動時点の (空の) 一覧で拡張側ファイルを初期化する
        syncExtensionRegistry();
        getLogger().info("VivecraftBedrockBridge v" + getDescription().getVersion() + " が有効になりました。");
    }

    /** メインループのスケジュールを config の間隔で (再) 登録する。reload 時にも呼ばれる。 */
    private void scheduleTickTask() {
        if (tickTask != null) {
            tickTask.cancel();
        }
        int interval = Math.max(1, getConfig().getInt("update-interval-ticks", 2));
        tickTask = Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, interval);
    }

    @Override
    public void onDisable() {
        for (Map.Entry<UUID, ArmorStand> entry : mannequins.entrySet()) {
            Player owner = Bukkit.getPlayer(entry.getKey());
            if (owner != null) {
                restoreVisibility(owner);
            }
            ArmorStand stand = entry.getValue();
            if (stand != null && !stand.isDead()) {
                stand.remove();
            }
        }
        mannequins.clear();
        vrAbsentTicks.clear();
        lastMirroredEquipment.clear();
        mannequinHeadItems.clear();
        geyserPoseActiveStands.clear();
        syncExtensionRegistry();
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        // 参加直後は表示出し分けを次tickで適用する
        Bukkit.getScheduler().runTaskLater(this, this::updateVisibility, 5L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID ownerId = event.getPlayer().getUniqueId();
        bodyYawLag.remove(ownerId);
        vrAbsentTicks.remove(ownerId);
        lastMirroredEquipment.remove(ownerId);
        mannequinHeadItems.remove(ownerId);
        ArmorStand stand = mannequins.remove(ownerId);
        if (stand != null) {
            geyserPoseActiveStands.remove(stand.getUniqueId());
        }
        if (stand != null && !stand.isDead()) {
            stand.remove();
        }
        if (stand != null) {
            syncExtensionRegistry();
        }
    }

    // ------------------------------------------------------------------
    // Geyser 拡張とのファイル連携 (Stage 2, v0.4.0)
    // 現在のマネキン (防具立て) のエンティティ UUID 一覧を、拡張がスポーン
    // イベントごとに読み直す mannequins.txt へ書き出す。一致した防具立ては
    // 拡張側でカスタムエンティティ定義 (vivecraftbedrockbridge:vr_avatar)
    // へ差し替えられ、統合版でプレイヤーのスキン姿に描画される。
    // ------------------------------------------------------------------

    private void syncExtensionRegistry() {
        try {
            File pluginsDir = getDataFolder().getParentFile();
            if (pluginsDir == null) {
                return;
            }
            Path dir = pluginsDir.toPath()
                    .resolve("Geyser-Spigot").resolve("extensions").resolve("VivecraftBedrockBridge");
            Files.createDirectories(dir);
            Path target = dir.resolve("mannequins.txt");
            List<String> lines = new ArrayList<>();
            for (ArmorStand stand : mannequins.values()) {
                if (stand != null) {
                    lines.add(stand.getUniqueId().toString());
                }
            }
            // 書き込み途中のファイルを拡張が読まないよう、一時ファイルへ書いてから差し替える
            Path tmp = dir.resolve("mannequins.txt.tmp");
            Files.write(tmp, lines, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicMoveFailed) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            getLogger().warning("Geyser 拡張へのマネキン一覧の書き出しに失敗しました: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // VSE メタデータ読み取り
    // ------------------------------------------------------------------

    /** VSE が所有するメタデータ値を返す。なければ null。 */
    private Object vseMeta(Player player, String key) {
        if (!player.hasMetadata(key)) {
            return null;
        }
        MetadataValue fallback = null;
        for (MetadataValue value : player.getMetadata(key)) {
            Plugin owner = value.getOwningPlugin();
            if (owner != null && owner.getName().equals(VSE_PLUGIN_NAME)) {
                try {
                    return value.value();
                } catch (Exception e) {
                    return null;
                }
            }
            if (fallback == null) {
                fallback = value;
            }
        }
        try {
            return fallback != null ? fallback.value() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private Location bodyPartPos(Player player, String part) {
        Object v = vseMeta(player, part + ".pos");
        return v instanceof Location ? (Location) v : null;
    }

    private boolean isVrPlayer(Player player) {
        return bodyPartPos(player, "head") != null;
    }

    // ------------------------------------------------------------------
    // メインループ
    // ------------------------------------------------------------------

    private void tick() {
        // tickCounter は「実行回数」でなく「経過 tick 数」で数える (ミーナのレビュー指摘, v0.3.1)
        tickCounter += Math.max(1, getConfig().getInt("update-interval-ticks", 2));
        boolean debugLog = getConfig().getBoolean("debug-pose-log", false);
        boolean demoMode = getConfig().getBoolean("demo-mode", false);
        // 非VR時のマネキン削除 (v0.5.2): ヘッドセットを外すと Vivecraft が
        // デスクトップモードへ落ち、head.pos メタデータが消える (= 非VR判定)。
        // ただし近接センサーのチャタリング等で短時間だけ消えることもあるため、
        // mannequin-hide-when-not-vr が true の間は即時削除せず、
        // mannequin-hide-delay-ticks (デフォルト 60 tick = 3秒) の間、連続して
        // 非VRが続いた場合にだけ削除する (ヒステリシス)。
        // false の場合は v0.5.1 までと同じく非VRになった瞬間に即時削除する。
        // デモモード中は従来どおり対象外 (マネキンは残る)。
        boolean hideWhenNotVr = getConfig().getBoolean("mannequin-hide-when-not-vr", true);
        int hideDelayTicks = Math.max(0, getConfig().getInt("mannequin-hide-delay-ticks", 60));
        int elapsedTicks = Math.max(1, getConfig().getInt("update-interval-ticks", 2));
        // 対象でなくなったプレイヤーのマネキンを片付ける (VR解除時など。しるふぁレビュー指摘, v0.1.1)
        boolean removedAny = mannequins.entrySet().removeIf(entry -> {
            Player owner = Bukkit.getPlayer(entry.getKey());
            if (owner == null) {
                return false; // 退出時は onQuit で処理
            }
            if (isVrPlayer(owner) || demoMode) {
                vrAbsentTicks.remove(entry.getKey());
                return false;
            }
            if (hideWhenNotVr) {
                int absent = vrAbsentTicks.merge(entry.getKey(), elapsedTicks, Integer::sum);
                if (absent < hideDelayTicks) {
                    return false; // 猶予期間内は残す (ポーズ更新は止まり、その場で静止する)
                }
            }
            vrAbsentTicks.remove(entry.getKey());
            restoreVisibility(owner);
            bodyYawLag.remove(entry.getKey());
            lastMirroredEquipment.remove(entry.getKey());
            mannequinHeadItems.remove(entry.getKey());
            ArmorStand stand = entry.getValue();
            if (stand != null) {
                geyserPoseActiveStands.remove(stand.getUniqueId());
            }
            if (stand != null && !stand.isDead()) {
                stand.remove();
            }
            getLogger().info(owner.getName() + " のマネキンを削除しました ("
                    + (hideWhenNotVr ? "非VR状態が " + hideDelayTicks + " tick 続いたため" : "対象外になったため") + ")。");
            return true;
        });
        boolean spawnedAny = false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            boolean vr = isVrPlayer(player);
            if (!vr && !demoMode) {
                continue;
            }
            ArmorStand stand = mannequins.get(player.getUniqueId());
            if (stand == null || stand.isDead()) {
                stand = spawnMannequin(player);
                mannequins.put(player.getUniqueId(), stand);
                // (再)生成時は装備ミラーのスナップショットを破棄し、この tick の
                // ミラーリングで全装備を強制適用する (v0.5.2)。スナップショットが
                // 残っていると「変化なし」と判定され、新しいマネキンが無装備の
                // ままになる事故が起きるため
                lastMirroredEquipment.remove(player.getUniqueId());
                spawnedAny = true;
            }
            if (vr) {
                updateMannequin(player, stand);
                if (debugLog && tickCounter % 10 == 0) {
                    logPose(player);
                }
            } else {
                updateDemoMannequin(player, stand);
            }
            // 本人の装備・手持ちをマネキンへ反映し、確定したポーズを Geyser 側へ送る (v0.5.0)
            updateMannequinEquipment(player, stand);
            pushPoseToGeyser(stand);
        }
        // 生成直後は即座に出し分けを適用し、新規マネキンや本人モデルが見える時間をなくす
        if (spawnedAny || (tickCounter % 20 == 0 && !mannequins.isEmpty())) {
            updateVisibility();
        }
        // マネキンの増減があったら拡張側の登録ファイルへ反映する (v0.4.0)
        if (spawnedAny || removedAny) {
            syncExtensionRegistry();
        }
    }

    private ArmorStand spawnMannequin(Player player) {
        ArmorStand stand = (ArmorStand) player.getWorld().spawnEntity(player.getLocation(), EntityType.ARMOR_STAND);
        stand.setArms(true);
        stand.setBasePlate(false);
        stand.setGravity(false);
        stand.setInvulnerable(true);
        stand.setCollidable(false);
        stand.setPersistent(false);
        stand.setCanPickupItems(false);
        stand.setSilent(true);
        // デフォルトでは全員から隠し、updateVisibility で見せる相手だけ showEntity する
        // (生成直後に全員へ見えてしまう穴と、本人に自分のマネキンが見える問題の対策。ミーナのレビュー指摘, v0.3.1)
        stand.setVisibleByDefault(false);
        stand.setCustomName(player.getName() + getConfig().getString("mannequin-name-suffix", " (VR)"));
        stand.setCustomNameVisible(true);
        // 頭にプレイヤーヘッドを被せて「その人らしさ」を近似する
        // (v0.5.1: config mannequin-player-head-fallback が true のときだけ。
        //  デフォルト false では兜スロットを空のままにし、統合版で素のスキンの頭が描かれる)
        ItemStack head = ownerHeadItem(player);
        mannequinHeadItems.put(player.getUniqueId(), head);
        if (getConfig().getBoolean("mannequin-player-head-fallback", false)) {
            stand.getEquipment().setHelmet(head.clone());
        }
        getLogger().info(player.getName() + " のマネキンを生成しました。");
        return stand;
    }

    /** 本人のプレイヤーヘッド (スキン付き) を作る。装備ミラーリングの兜フォールバックにも使う。 */
    private ItemStack ownerHeadItem(Player player) {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        if (head.getItemMeta() instanceof SkullMeta) {
            SkullMeta meta = (SkullMeta) head.getItemMeta();
            meta.setOwningPlayer(player);
            head.setItemMeta(meta);
        }
        return head;
    }

    private void updateMannequin(Player player, ArmorStand stand) {
        Location headLoc = bodyPartPos(player, "head");
        if (headLoc == null) {
            return;
        }

        // 体の向き: 腰 (FBT時) -> 頭 の優先順で決める。
        // 腰がない場合は頭に即時追従させず、遅れて追従させる (首振りが全身回転になるのを防ぐ。ミーナのレビュー指摘, v0.3.1)
        Location waistLoc = bodyPartPos(player, "waist");
        float bodyYaw;
        if (waistLoc != null) {
            bodyYaw = waistLoc.getYaw();
            bodyYawLag.put(player.getUniqueId(), bodyYaw);
        } else {
            float target = headLoc.getYaw();
            Float prev = bodyYawLag.get(player.getUniqueId());
            if (prev == null) {
                bodyYaw = target;
            } else {
                float delta = normalizeAngle(target - prev);
                float maxStep = 6.0f; // 1回の更新で最大6度まで (間隔2tickなら約60度/秒)
                float step = Math.max(-maxStep, Math.min(maxStep, delta));
                bodyYaw = prev + step;
            }
            bodyYawLag.put(player.getUniqueId(), bodyYaw);
        }

        Location base = player.getLocation().clone();
        base.setYaw(bodyYaw);
        base.setPitch(0f);
        stand.teleport(base);

        // 頭ポーズ: 体の向きとの相対角度にする
        float relYaw = normalizeAngle(headLoc.getYaw() - bodyYaw);
        stand.setHeadPose(new EulerAngle(Math.toRadians(headLoc.getPitch()), Math.toRadians(relYaw), 0));

        // 腕ポーズ: 肩位置から手位置への方向を角度に変換 (簡易IK近似)
        // Bukkit の yaw 方向ベクトル (前方) は (-sin yaw, 0, cos yaw)。
        // 右方向は前方を水平に -90 度回した (-cos yaw, 0, -sin yaw)。
        Vector forward = yawToVector(bodyYaw);
        Vector right = new Vector(-Math.cos(Math.toRadians(bodyYaw)), 0, -Math.sin(Math.toRadians(bodyYaw)));

        // 肩位置: 頭 (HMD) の約0.32m下。足元+固定値でなく頭基準にすることで、
        // しゃがみや seated でも肩と手の相対位置が崩れにくい (v0.3.0)
        Location shoulderBase = headLoc.clone().add(0, -0.32, 0);
        Location rightHand = bodyPartPos(player, "righthand");
        Location leftHand = bodyPartPos(player, "lefthand");
        if (rightHand != null) {
            Location shoulder = shoulderBase.clone().add(right.clone().multiply(0.24));
            stand.setRightArmPose(directionToArmPose(shoulder, rightHand, forward, right));
        }
        if (leftHand != null) {
            Location shoulder = shoulderBase.clone().add(right.clone().multiply(-0.24));
            stand.setLeftArmPose(directionToArmPose(shoulder, leftHand, forward, right));
        }

        // 脚ポーズ: FBT で足データがある場合のみ。
        // 股関節の高さは waist メタデータがあればその位置、なければ足元+0.86m。
        Location hipBase = waistLoc != null ? waistLoc.clone() : base.clone().add(0, 0.86, 0);
        Location rightFoot = bodyPartPos(player, "rightfoot");
        Location leftFoot = bodyPartPos(player, "leftfoot");
        if (rightFoot != null) {
            Location hip = hipBase.clone().add(right.clone().multiply(0.11));
            stand.setRightLegPose(directionToArmPose(hip, rightFoot, forward, right));
        }
        if (leftFoot != null) {
            Location hip = hipBase.clone().add(right.clone().multiply(-0.11));
            stand.setLeftLegPose(directionToArmPose(hip, leftFoot, forward, right));
        }
    }

    // ------------------------------------------------------------------
    // デモモード (VR実機なしで統合版表示と出し分けを検証するための擬似ポーズ)
    // ------------------------------------------------------------------

    private void updateDemoMannequin(Player player, ArmorStand stand) {
        Location base = player.getLocation().clone();
        base.setPitch(0f);
        stand.teleport(base);

        // tickCounter は経過 tick 数。係数は従来 (実行回数ベース) と同じ波の速さになるよう調整
        double t = tickCounter * 0.125;
        // 頭: プレイヤーの視線方向 + ゆっくり左右に揺れる
        stand.setHeadPose(new EulerAngle(
            Math.toRadians(player.getLocation().getPitch()),
            Math.toRadians(Math.sin(t * 0.5) * 20),
            0));
        // 右腕: 大きく上げて振る (統合版で動きが届くか一番分かりやすいポーズ)
        stand.setRightArmPose(new EulerAngle(
            -2.2 + Math.sin(t) * 0.35,
            0,
            Math.sin(t) * 0.45));
        // 左腕: ゆっくり前後に振る
        stand.setLeftArmPose(new EulerAngle(Math.sin(t * 0.5) * 0.6, 0, 0.12));
        // 脚: 交互に小さく前後 (その場で足踏み風)
        stand.setRightLegPose(new EulerAngle(Math.sin(t * 0.5) * 0.35, 0, 0));
        stand.setLeftLegPose(new EulerAngle(-Math.sin(t * 0.5) * 0.35, 0, 0));
    }

    // ------------------------------------------------------------------
    // 装備ミラーリング (v0.5.0)
    // 本人の防具・手持ちアイテムをマネキン (防具立て) へコピーする。
    // 毎 tick、内容が変わったときだけ適用する (スナップショット比較)。
    // 兜が空の間は、config mannequin-player-head-fallback が true の場合に限り、
    // 従来どおり本人のプレイヤーヘッドを被せて「その人らしさ」を出す (v0.5.1)。
    // デフォルト (false) では兜スロットを空のままにする: 統合版ではプレイヤーヘッド
    // アイテムが素のスキンでなくスティーブの頭として描画されてしまうため
    // (2026-12-09 本人目視)。Java 側マネキンは通常非表示なので影響は小さい。
    // ------------------------------------------------------------------

    private void updateMannequinEquipment(Player player, ArmorStand stand) {
        PlayerInventory inv = player.getInventory();
        ItemStack[] desired = new ItemStack[6];
        desired[0] = inv.getHelmet();
        if (desired[0] == null || desired[0].getType() == Material.AIR) {
            desired[0] = getConfig().getBoolean("mannequin-player-head-fallback", false)
                    ? mannequinHeadItems.computeIfAbsent(player.getUniqueId(), id -> ownerHeadItem(player))
                    : null;
        }
        desired[1] = inv.getChestplate();
        desired[2] = inv.getLeggings();
        desired[3] = inv.getBoots();
        desired[4] = inv.getItemInMainHand();
        desired[5] = inv.getItemInOffHand();

        ItemStack[] last = lastMirroredEquipment.get(player.getUniqueId());
        if (last != null && last.length == desired.length) {
            boolean same = true;
            for (int i = 0; i < desired.length; i++) {
                if (!itemStackEquals(last[i], desired[i])) {
                    same = false;
                    break;
                }
            }
            if (same) {
                return;
            }
        }
        EntityEquipment eq = stand.getEquipment();
        if (eq == null) {
            return;
        }
        eq.setHelmet(cloneOrNull(desired[0]));
        eq.setChestplate(cloneOrNull(desired[1]));
        eq.setLeggings(cloneOrNull(desired[2]));
        eq.setBoots(cloneOrNull(desired[3]));
        eq.setItemInMainHand(cloneOrNull(desired[4]));
        eq.setItemInOffHand(cloneOrNull(desired[5]));
        ItemStack[] snapshot = new ItemStack[desired.length];
        for (int i = 0; i < desired.length; i++) {
            snapshot[i] = cloneOrNull(desired[i]);
        }
        lastMirroredEquipment.put(player.getUniqueId(), snapshot);
    }

    private boolean itemStackEquals(ItemStack a, ItemStack b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.equals(b);
    }

    private ItemStack cloneOrNull(ItemStack item) {
        return item == null ? null : item.clone();
    }

    // ------------------------------------------------------------------
    // Geyser ポーズ連携 (v0.5.0, CHANNEL 1: プラグインから直接送信)
    // 拡張が差し替えたカスタムエンティティへ、防具立てに確定したポーズ角度を
    // エンティティプロパティ (vb_*) として毎 tick 送る。統合版側ではリソース
    // パックのアニメーションが query.property で骨回転に変換する。
    //
    // ハンドルの取得経路: GeyserApi にはプロパティ参照 API がないため、
    // 差し替え済みエンティティの definition().properties() (公開 API) から
    // 識別子で照合して取得し、キャッシュする。
    // プラグインが計算しない部位 (前腕・すね) は 0 を送る。胴は防具立ての
    // BodyPose をそのまま使う (現状は常に 0 で、体の向きはエンティティ自体の
    // 回転として別途届く)。
    // 連携の失敗は tick ループを止めない (警告は最大 600 tick に1回)。
    // ------------------------------------------------------------------

    /** 防具立ての現在ポーズを POSE_PROPERTY_NAMES と同順の度数配列にする。 */
    private float[] currentPoseDegrees(ArmorStand stand) {
        float[] v = new float[POSE_PROPERTY_NAMES.length];
        EulerAngle head = stand.getHeadPose();
        EulerAngle body = stand.getBodyPose();
        EulerAngle rArm = stand.getRightArmPose();
        EulerAngle lArm = stand.getLeftArmPose();
        EulerAngle rLeg = stand.getRightLegPose();
        EulerAngle lLeg = stand.getLeftLegPose();
        v[0] = degrees(head.getX());
        v[1] = degrees(head.getY());
        v[2] = degrees(head.getZ());
        v[3] = degrees(body.getX());
        v[4] = degrees(body.getY());
        // torso_z のプロパティは存在しない
        // 腕は v0.5.1 のねじれ除去変換を通す (下記 armSwingDegrees 参照)
        float[] rArmDeg = armSwingDegrees(rArm);
        v[5] = rArmDeg[0];
        v[6] = rArmDeg[1];
        v[7] = rArmDeg[2];
        // vb_rfore_* (8..10) は前腕を個別に計算しないため 0
        float[] lArmDeg = armSwingDegrees(lArm);
        v[11] = lArmDeg[0];
        v[12] = lArmDeg[1];
        v[13] = lArmDeg[2];
        // vb_lfore_* (14..16) は 0
        v[17] = degrees(rLeg.getX());
        v[18] = degrees(rLeg.getY());
        v[19] = degrees(rLeg.getZ());
        // vb_rshin_* (20..22) は 0
        v[23] = degrees(lLeg.getX());
        v[24] = degrees(lLeg.getY());
        v[25] = degrees(lLeg.getZ());
        // vb_lshin_* (26..28) は 0
        return v;
    }

    private float degrees(double radians) {
        return (float) Math.toDegrees(radians);
    }

    // ------------------------------------------------------------------
    // 腕のねじれ除去 (v0.5.1)
    // プラグインの腕ポーズは directionToArmPose が作る (rx, 0, rz) で、
    // Java (ModelPart.translateAndRotate の Quaternionf.rotationZYX) と
    // 統合版 (アニメーション回転) はどちらも「X→Y→Z の順に適用
    // (行列 Rz・Ry・Rx)」という同じ合成順序のため、同じ角度を送れば
    // 3次元姿勢そのものは一致する。ところがこの (rx, 0, rz) 表現は、
    // 腕の長軸まわりのねじれ (twist) を含んでおり、腕を斜めに上げると
    // 手元のアイテムだけが不自然にひねれて見えた (2026-12-09 本人指摘)。
    // そこで送信前に swing-twist 分解を行い、腕の向き (静止方向 (0,-1,0) を
    // 現在の腕方向へ最短弧で回す swing 成分) だけを残し、twist 成分を
    // 取り除いた Euler 角 (X, Y, Z / 度) を返す。腕の向きは完全に保存され、
    // 手元はニュートラルなロールになる。防具立て自体のポーズ (Java 側) は
    // 変更せず、Geyser へ送る値だけを変換する。
    // ------------------------------------------------------------------

    private float[] armSwingDegrees(EulerAngle arm) {
        double x = arm.getX();
        double y = arm.getY();
        double z = arm.getZ();
        double cx = Math.cos(x), sx = Math.sin(x);
        double cy = Math.cos(y), sy = Math.sin(y);
        double cz = Math.cos(z), sz = Math.sin(z);
        // R = Rz * Ry * Rx の第2列から、腕の静止方向 (0,-1,0) の行き先 d = -R*(0,1,0) を得る
        double m01 = cz * sy * sx - sz * cx;
        double m11 = sz * sy * sx + cz * cx;
        double m21 = cy * sx;
        double dx = -m01;
        double dy = -m11;
        double dz = -m21;
        // swing: (0,-1,0) から d への最短弧クォータニオン (axis = a x d, w = 1 + a.d)
        double qx = -dz;
        double qy = 0.0;
        double qz = dx;
        double qw = 1.0 - dy;
        double norm = Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        double[] euler;
        if (norm < 1.0e-9) {
            // d が静止方向と真逆 (腕を真上): X 軸まわり 180 度とする
            euler = new double[]{Math.PI, 0.0, 0.0};
        } else {
            qx /= norm;
            qy /= norm;
            qz /= norm;
            qw /= norm;
            // クォータニオン -> 回転行列 S
            double s20 = 2.0 * (qx * qz - qy * qw);
            double s21 = 2.0 * (qy * qz + qx * qw);
            double s22 = 1.0 - 2.0 * (qx * qx + qy * qy);
            double s10 = 2.0 * (qx * qy + qz * qw);
            double s00 = 1.0 - 2.0 * (qy * qy + qz * qz);
            double s12 = 2.0 * (qy * qz - qx * qw);
            double s11 = 1.0 - 2.0 * (qx * qx + qz * qz);
            // S を Rz * Ry * Rx 形式の Euler 角へ分解する
            double ey = Math.asin(Math.max(-1.0, Math.min(1.0, -s20)));
            double ex;
            double ez;
            if (Math.abs(Math.cos(ey)) > 1.0e-6) {
                ex = Math.atan2(s21, s22);
                ez = Math.atan2(s10, s00);
            } else {
                ez = 0.0;
                ex = Math.atan2(-s12, s11);
            }
            euler = new double[]{ex, ey, ez};
        }
        return new float[]{degrees(euler[0]), degrees(euler[1]), degrees(euler[2])};
    }

    private void pushPoseToGeyser(ArmorStand stand) {
        if (Bukkit.getPluginManager().getPlugin("Geyser-Spigot") == null) {
            return;
        }
        Throwable failure = null;
        try {
            GeyserApi api = GeyserApi.api();
            if (api == null) {
                return;
            }
            float[] values = null;
            for (GeyserConnection connection : api.onlineConnections()) {
                try {
                    GeyserEntity entity = connection.entities().byUuid(stand.getUniqueId());
                    if (entity == null) {
                        continue;
                    }
                    if (geyserPoseHandles == null) {
                        resolveGeyserPoseHandles(entity);
                        if (geyserPoseHandles == null) {
                            continue;
                        }
                    }
                    if (values == null) {
                        values = currentPoseDegrees(stand);
                    }
                    final float[] vals = values;
                    final GeyserFloatEntityProperty[] handles = geyserPoseHandles;
                    entity.updatePropertiesBatched(updater -> {
                        for (int i = 0; i < handles.length; i++) {
                            if (handles[i] != null) {
                                updater.update(handles[i], vals[i]);
                            }
                        }
                    }, false);
                    if (geyserPoseActiveStands.add(stand.getUniqueId())) {
                        getLogger().info("[pose-link] マネキン " + stand.getUniqueId()
                                + " のポーズ送信を開始しました (Geyser エンティティプロパティ経由)");
                    }
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    }
                }
            }
        } catch (Throwable t) {
            failure = t;
        }
        if (failure != null && tickCounter - lastGeyserLinkWarnTick >= 600) {
            lastGeyserLinkWarnTick = tickCounter;
            getLogger().warning("Geyser ポーズ連携でエラーが発生しました (連携のみ無効化され、他機能は継続します): " + failure);
        }
    }

    /** 差し替え済みエンティティの定義から、登録済み float プロパティのハンドルを識別子で解決する。 */
    private void resolveGeyserPoseHandles(GeyserEntity entity) {
        try {
            if (entity.definition() == null || entity.definition().properties() == null) {
                return;
            }
            Map<String, GeyserFloatEntityProperty> byIdentifier = new HashMap<>();
            for (GeyserEntityProperty<?> property : entity.definition().properties()) {
                if (property instanceof GeyserFloatEntityProperty) {
                    GeyserFloatEntityProperty floatProperty = (GeyserFloatEntityProperty) property;
                    byIdentifier.put(property.identifier().namespace() + ":" + property.identifier().path(), floatProperty);
                }
            }
            GeyserFloatEntityProperty[] resolved = new GeyserFloatEntityProperty[POSE_PROPERTY_NAMES.length];
            int found = 0;
            for (int i = 0; i < POSE_PROPERTY_NAMES.length; i++) {
                resolved[i] = byIdentifier.get(POSE_PROPERTY_NAMESPACE + ":" + POSE_PROPERTY_NAMES[i]);
                if (resolved[i] != null) {
                    found++;
                }
            }
            if (found == 0) {
                return;
            }
            geyserPoseHandles = resolved;
            getLogger().info("[pose-link] Geyser エンティティプロパティのハンドルを解決しました (" + found + "/" + POSE_PROPERTY_NAMES.length + ")");
            if (found < POSE_PROPERTY_NAMES.length) {
                getLogger().warning("[pose-link] 一部のプロパティが定義に見つかりませんでした。見つからなかった部位は 0 のままになります");
            }
        } catch (Throwable t) {
            if (tickCounter - lastGeyserLinkWarnTick >= 600) {
                lastGeyserLinkWarnTick = tickCounter;
                getLogger().warning("Geyser ポーズ連携のハンドル解決に失敗しました: " + t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 表示の出し分け (Phase 3: VRモード・デモモード共通)
    // 統合版プレイヤーには本人の通常モデルを隠してマネキンを見せ、
    // Java版プレイヤーにはマネキンを隠して通常モデルを見せる。
    // ------------------------------------------------------------------

    private void updateVisibility() {
        if (mannequins.isEmpty()) {
            return;
        }
        // 目視確認用トグル: true の間は Java 版プレイヤーにもマネキンを見せる
        boolean showToJava = getConfig().getBoolean("show-mannequin-to-java", false);
        for (Map.Entry<UUID, ArmorStand> entry : mannequins.entrySet()) {
            Player owner = Bukkit.getPlayer(entry.getKey());
            ArmorStand stand = entry.getValue();
            if (owner == null || stand == null || stand.isDead()) {
                continue;
            }
            for (Player viewer : Bukkit.getOnlinePlayers()) {
                if (viewer.getUniqueId().equals(owner.getUniqueId())) {
                    continue;
                }
                if (isBedrockPlayer(viewer)) {
                    viewer.hideEntity(this, owner);
                    viewer.showEntity(this, stand);
                } else if (showToJava) {
                    viewer.showEntity(this, owner);
                    viewer.showEntity(this, stand);
                } else {
                    viewer.showEntity(this, owner);
                    viewer.hideEntity(this, stand);
                }
            }
        }
    }

    /** 出し分けを解除し、全員に本人モデルが見える状態へ戻す。 */
    private void restoreVisibility(Player owner) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (!viewer.getUniqueId().equals(owner.getUniqueId())) {
                viewer.showEntity(this, owner);
            }
        }
    }

    /** Floodgate 経由の統合版プレイヤーかどうか。Floodgate API を反射で参照する。 */
    private boolean isBedrockPlayer(Player player) {
        // 解決できていない間は 100 tick に1回だけ再試行する
        // (getInstance() が null を返す時期に失敗を固定しないため。ミーナのレビュー指摘, v0.3.1)
        if (floodgateIsPlayerMethod == null && tickCounter - lastFloodgateAttemptTick >= 100) {
            lastFloodgateAttemptTick = tickCounter;
            try {
                Plugin fg = Bukkit.getPluginManager().getPlugin("floodgate");
                if (fg != null) {
                    Class<?> apiClass = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                    Object api = apiClass.getMethod("getInstance").invoke(null);
                    if (api != null) {
                        floodgateIsPlayerMethod = apiClass.getMethod("isFloodgatePlayer", UUID.class);
                        floodgateApiHolder = api;
                    }
                }
            } catch (Exception e) {
                getLogger().warning("Floodgate API の参照に失敗しました: " + e.getMessage());
            }
        }
        if (floodgateIsPlayerMethod == null || floodgateApiHolder == null) {
            return false;
        }
        try {
            Object result = floodgateIsPlayerMethod.invoke(floodgateApiHolder, player.getUniqueId());
            return Boolean.TRUE.equals(result);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 関節 (肩/腰) から末端 (手/足) へのワールド方向を、防具立ての部位ポーズ
     * (EulerAngle, ラジアン) に変換する近似。
     * 部位のデフォルト方向は真下 (0,-1,0)。X 回転 = 前後の振り、Z 回転 = 左右の開き。
     * rx の分母は localY 単体でなく hypot(localX, localY) を使う: 腕が水平付近
     * (localY≈0) でも前後角が ±90 度に張り付かず、斜め方向を正しく分解できる
     * (ミーナのレビュー指摘, v0.3.1)。符号の最終確認はデモ/実機で行う。
     */
    private EulerAngle directionToArmPose(Location joint, Location target, Vector forward, Vector right) {
        Vector d = target.toVector().subtract(joint.toVector());
        if (d.lengthSquared() < 1.0e-6) {
            return EulerAngle.ZERO;
        }
        d.normalize();
        double localX = d.dot(right);       // 右が +
        double localY = d.getY();          // 上が +
        double localZ = d.dot(forward);    // 前が +
        double rx = Math.atan2(-localZ, Math.hypot(localX, localY));
        double rz = Math.atan2(localX, -localY);
        return new EulerAngle(rx, 0, rz);
    }

    private Vector yawToVector(float yaw) {
        double rad = Math.toRadians(yaw);
        return new Vector(-Math.sin(rad), 0, Math.cos(rad));
    }

    private float normalizeAngle(float angle) {
        while (angle > 180f) {
            angle -= 360f;
        }
        while (angle < -180f) {
            angle += 360f;
        }
        return angle;
    }

    // ------------------------------------------------------------------
    // Phase 1 実証用ログ
    // ------------------------------------------------------------------

    private void logPose(Player player) {
        StringBuilder sb = new StringBuilder("[pose] ").append(player.getName());
        String[] parts = {"head", "righthand", "lefthand", "waist", "rightfoot", "leftfoot", "rightelbow", "leftelbow"};
        for (String part : parts) {
            Location loc = bodyPartPos(player, part);
            if (loc != null) {
                sb.append(String.format(" %s=(%.2f,%.2f,%.2f)", part, loc.getX(), loc.getY(), loc.getZ()));
            }
        }
        getLogger().info(sb.toString());
    }

    // ------------------------------------------------------------------
    // コマンド
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("vivebridge")) {
            return false;
        }
        String sub = args.length > 0 ? args[0].toLowerCase() : "status";
        switch (sub) {
            case "reload":
                reloadConfig();
                scheduleTickTask();
                sender.sendMessage("[ViveBridge] config を再読み込みし、更新間隔も再適用しました。");
                return true;
            case "status":
            default:
                int vrCount = 0;
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (isVrPlayer(p)) {
                        vrCount++;
                        sender.sendMessage("[ViveBridge] VR: " + p.getName()
                            + " / マネキン: " + (mannequins.containsKey(p.getUniqueId()) ? "あり" : "なし"));
                    }
                }
                sender.sendMessage("[ViveBridge] VRプレイヤー " + vrCount + " 人 / マネキン " + mannequins.size() + " 体"
                    + " / デモモード: " + (getConfig().getBoolean("demo-mode", false) ? "ON" : "OFF")
                    + " / Java向けマネキン表示: " + (getConfig().getBoolean("show-mannequin-to-java", false) ? "ON" : "OFF")
                    + " / ヘッドフォールバック: " + (getConfig().getBoolean("mannequin-player-head-fallback", false) ? "ON" : "OFF")
                    + " / 非VR時マネキン非表示: " + (getConfig().getBoolean("mannequin-hide-when-not-vr", true)
                        ? "ON (" + Math.max(0, getConfig().getInt("mannequin-hide-delay-ticks", 60)) + " tick)" : "OFF"));
                return true;
        }
    }
}
