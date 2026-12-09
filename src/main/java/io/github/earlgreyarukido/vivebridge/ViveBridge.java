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
 * VivecraftBedrockBridge (v0.7.0)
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
 * Stage 3: 肘の2ボーン化 (v0.6.0, S3-1)、脚モーション層 (v0.7.0, S3-2:
 * トラッキングモード検出 + 3点トラッキング向け手続き歩行 + FBT 実データ
 * パススルー)。設計は docs/stage3-design.md
 *
 * VSE メタデータ仕様 (VSE ソース org.vivecraft.util.MetadataHelper より):
 *   部位キー: head / righthand / lefthand / waist / rightfoot / leftfoot /
 *             rightknee / leftknee / rightelbow / leftelbow
 *             (手足・腰などは Vivecraft の FBT モードに応じて有効になる)
 *   各部位: "<key>.pos" -> Location (向き付き), "<key>.dir" -> Vector,
 *           "<key>.rot" -> float[]{w, x, y, z} (クォータニオン)
 *   その他: "seated" -> boolean, "height" -> float, "lefthanded" -> boolean
 *   注意 (v0.6.4 実測): "<key>.rot" は部位によらず常に頭のクォータニオンを
 *   返す (VSE MetadataHelper の .rot callable が部位引数を取らず HEAD 固定)。
 *   部位ごとの実回転は ViveMain.getVivePlayer(UUID).getBodyPartOrientation
 *   (VRBodyPart) を反射で引く (vseHandOrientation)。
 */
public class ViveBridge extends JavaPlugin implements Listener {

    private static final String VSE_PLUGIN_NAME = "Vivecraft-Spigot-Extension";

    private final Map<UUID, ArmorStand> mannequins = new HashMap<>();
    // 非VR状態が連続した経過 tick 数 (オーナー UUID -> tick)。v0.5.2 の
    // マネキン削除ヒステリシス用カウンタで、VR 復帰時にリセットされる
    private final Map<UUID, Integer> vrAbsentTicks = new HashMap<>();
    private final Map<UUID, Float> bodyYawLag = new HashMap<>();
    // Stage 3 (S3-1, v0.6.0): 肘IKの状態。オーナー UUID -> 腕ごとの IK 結果
    // (上腕の絶対 Euler / 前腕の相対 Euler) と前フレームの肘平面法線。
    // ポーズ計算 (updateMannequin) で解いて保持し、プロパティ送信
    // (currentPoseDegrees) で参照する
    private final Map<UUID, ArmIkState> armIkRight = new HashMap<>();
    private final Map<UUID, ArmIkState> armIkLeft = new HashMap<>();
    // Stage 3 (S3-2, v0.7.0): 脚モーション層の状態。legIkRight/Left は
    // 脚ごとの IK 結果 (大腿の絶対 Euler / 脛の相対 Euler) で、プロパティ
    // 送信 (currentPoseDegrees) で参照する。legMotion はプレイヤーごとの
    // トラッキングモード検出・歩行生成・しゃがみ検出の状態
    private final Map<UUID, LegIkState> legIkRight = new HashMap<>();
    private final Map<UUID, LegIkState> legIkLeft = new HashMap<>();
    private final Map<UUID, LegMotionState> legMotion = new HashMap<>();
    // v0.6.3: /vivebridge ikdebug のワンショットキャプチャ用。
    // armed に入っているプレイヤーは次のポーズ更新で詳細記録をログへ出し、
    // ikDebugLast にも残す (コマンド再実行で送信者へ表示する)
    private final Set<UUID> ikDebugArmed = new HashSet<>();
    private final Map<UUID, String> ikDebugLast = new HashMap<>();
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

    // ------------------------------------------------------------------
    // Stage 3 (S3-1) 肘の2ボーンIKの定数 (設計: docs/stage3-design.md)
    // 骨の長さはパックのジオメトリ (pack/resource_pack/models/entity/
    // vr_avatar.geo.json) のピボット間距離に合わせる: 肩ピボット y=22 ->
    // 肘ピボット y=18 = 4px = 0.25m (上腕)、肘ピボット y=18 -> 前腕
    // キューブ下端 (手首) y=12 = 6px = 0.375m (前腕)。
    // ------------------------------------------------------------------
    private static final double ARM_UPPER_LENGTH = 0.25;
    private static final double ARM_FOREARM_LENGTH = 0.375;
    // ポールベクトル (体ローカル座標: +X=右 / +Y=上 / +Z=前)。肘は体の
    // 斜め後方・外側・下方へ逃がす (stage3-design.md の Q1 決定: 非FBT時の
    // 簡易2ボーンIK代用)。外側成分は腕の左右で符号を反転させる
    private static final double ELBOW_POLE_OUTWARD = 0.30;
    private static final double ELBOW_POLE_DOWN = -1.0;
    private static final double ELBOW_POLE_BACK = -0.55;
    /** 肘の最大屈曲角 (解剖学的クランプ。同設計の指摘9: クランプ後に df を再生成する)。 */
    private static final double ELBOW_MAX_FLEX_DEG = 160.0;
    /**
     * 肘平面の法線 (du x df) を信頼できる最小の屈曲角 (同設計の指摘8)。
     * これ以上では法線がツイストを決める。これ未満はデッドゾーンとして
     * 前フレームの法線を使い、平面合わせのブレンド率だけを落とす (指摘9)。
     */
    private static final double ELBOW_PLANE_MIN_FLEX_DEG = 15.0;
    private static final double ELBOW_PLANE_BLEND_START_DEG = 5.0;
    /** デッドゾーンで法線が未確定のときに使う初期値 (体ローカル)。腕を前に曲げる際のヒンジ軸の向き。 */
    private static final double[] ELBOW_DEFAULT_NORMAL = {-1.0, 0.0, 0.0};

    // ------------------------------------------------------------------
    // v0.6.1: フレーム連続化と胴体押し出しの定数
    //
    // フレーム連続化: 上腕フレームのローカル X 軸を前フレームから平行輸送し、
    // 肘平面の法線への「寄せ」は 1 更新あたりの角度上限付きで緩やかに行う。
    // GAIN は目標角差への追従率、上限は振り回し中のロール暴走を防ぐためのもの。
    // ------------------------------------------------------------------
    /** フレーム寄せの追従率 (目標角差にこの割合だけ 1 更新で近づく)。 */
    private static final double FRAME_CORRECTION_GAIN = 0.5;
    /** フレーム寄せの 1 更新あたりの上限 (度)。更新間隔 2tick = 10Hz なので最大 100 度/秒。
     * 速い往復運動 (手を振る等) で肘平面が振動しても、寄せがそれを追いかけて
     * ロールを注入しないよう、意図的に鈍くしてある。 */
    private static final double FRAME_CORRECTION_MAX_STEP_DEG = 10.0;

    // 胴体ボリューム (楕円体)。v0.6.3 でアンカー方式を変更した: 中心は
    // 「プラグイン肩推定」基準でなく「描画される肩ピボット」基準で置く
    // (下記の描画アンカー参照)。ピボットから内側 0.3725m・下方 0.24m。
    // ピボット自体が体の中心線から ±0.3125m の位置にあるため、中心は
    // 中心線を 0.06m 越えたあたりになる。腕を下ろした姿勢の肘や肩関節は
    // 楕円の外に出るよう調整済みで、通常姿勢では押し出しは発動しない
    private static final double TORSO_CENTER_IN_FROM_PIVOT = 0.3725;
    private static final double TORSO_CENTER_DOWN = 0.24;
    private static final double TORSO_RADIUS_X = 0.22;
    private static final double TORSO_RADIUS_Y = 0.40;
    private static final double TORSO_RADIUS_Z = 0.155;

    // ------------------------------------------------------------------
    // v0.6.3: 描画アンカー (レンダリング原点とのずれ補正)
    //
    // v0.6.2 までのモデルは「プラグインの肩推定 (head.pos の 0.32m 下、
    // 頭の中心から ±0.24m)」と「実際に描画される肩ピボット」が、x の
    // 0.0725m 差を除いて一致する前提だった。しかし描画ピボットは
    // マネキンの足元 + 22px = 1.375m に固定されており、プラグインの肩は
    // 頭 (HMD) に追従する。目の高さが 1.62m でも +0.075m、1.50m なら
    // +0.195m だけ描画側の肩・胴体が上にあり、頭を手へ寄せるリーン時は
    // 水平方向にもずれる。このずれは方向追従には効かないが、胴体近傍の
    // めり込み判定では致命的で、v0.6.2 の「ハーネスでは面一、実機では
    // 前腕が埋まる」乖離の主因だった。そこで毎更新、足元位置とジオメ
    // トリ実寸から描画ピボットのワールド位置を復元し、プラグイン肩推定
    // からのオフセット (体ローカル) をソルバーへ渡す。楕円体・胴体
    // ボックス・描画セグメントはすべてこのアンカー基準で評価する。
    // anchorOff = (sideSign * 0.0725, 0, 0) のとき v0.6.2 のモデルと
    // 完全に一致する (回帰検証はこの値で行う)。
    // ------------------------------------------------------------------
    /** 描画される肩ピボットの高さ (ジオメトリの腕ピボット y=22px)。 */
    private static final double RENDER_PIVOT_HEIGHT = 1.375;
    /** 描画される肩ピボットの体の中心線からの距離 (ジオメトリ |x| = 5px)。 */
    private static final double RENDER_PIVOT_OUT = 0.3125;

    // ------------------------------------------------------------------
    // v0.6.2: 描画セグメント (前腕カプセル + 手ボリューム) と胴体ボックスの
    // 干渉解消の定数。胴体ボックスはパックのジオメトリの実寸そのもの:
    // body キューブ x ±4px = ±0.25m / y 12〜24px (中心は描画ピボットの
    // 0.25m 下、半高 0.375m) / z ±2px = ±0.125m。中心の x は描画ピボット
    // から中心線へ RENDER_PIVOT_OUT 戻した位置。腕キューブは 4px 幅
    // (半径 0.125m)。モデル自体、腕の内面が胴体側面へ 1px = 0.0625m
    // 沈むのが素の重なり (フラッシュ) であり、押し出しの目標は
    // 「めり込みがこの素の重なり以下」になること。
    // ------------------------------------------------------------------
    private static final double TORSO_BOX_DOWN_FROM_PIVOT = 0.25;
    private static final double TORSO_BOX_HALF_X = 0.25;
    private static final double TORSO_BOX_HALF_Y = 0.375;
    private static final double TORSO_BOX_HALF_Z = 0.125;
    /** 前腕カプセルの半径 (腕キューブ 4px 幅の半分)。 */
    private static final double ARM_SEGMENT_RADIUS = 0.125;
    /** 手ボリューム (手首から前腕方向へ伸ばすカプセル) の半径と長さ。
     * v0.6.6: パックには手のキューブが存在しない (forearm の先は
     * 仮想セグメント) ため、診断ラウンド (recon) の物差しと同じ
     * 0.10 を近接判定でも使うよう統一した (従来の近接判定は
     * 前腕と同じ 0.125 で過大評価していた)。 */
    private static final double HAND_SEGMENT_RADIUS = 0.10;
    private static final double HAND_SEGMENT_LENGTH = 0.12;
    /** モデル素の重なり (1px) を上限とする、許容するカプセルのめり込み量。
     * v0.6.4: 通常モード (自然な姿勢) の停止条件として引き続き使う。
     * 厳密モード (体に押し当てる姿勢) では使わない。 */
    private static final double TORSO_FLUSH_PENETRATION = 0.0625;
    /** v0.6.4: 厳密モードで使う、表面メトリクス (断面支持量で膨らませた
     * 胴体ボックス) に対する許容めり込み。表面同士の重なりをほぼ 0 に
     * するための判定で、浮動小数の余裕として 2mm だけ残す。 */
    private static final double SEGMENT_SURFACE_EPS = 0.002;
    /**
     * v0.6.4: 手ターゲットが胴体の前面からこの距離以内 (または内部)
     * にあれば「体に押し当てている」とみなし厳密モードで解く閾値。
     * 実測キャプチャ3 (気をつけ肘曲げ) の手ターゲットは前面から
     * 0.043m 手前で厳密側、顔の前に手を上げる姿勢は前面の矩形から
     * 0.11m 離れていて通常側、その中間に置いた。
     */
    private static final double FRONT_STRICT_DIST = 0.07;
    /** v0.6.4: 前面近接の判定で、前面の矩形を内側へ縮める量
     * (肩のカラムを押し当て判定から外すため)。 */
    private static final double FRONT_STRICT_MARGIN = 0.05;
    /** v0.6.4: 厳密モードでの手ターゲットの累積移動量の上限。
     * 通常モードは SEGMENT_PUSH_MAX_TRAVEL のまま。 */
    private static final double STRICT_HAND_TRAVEL_CAP = 0.30;
    /** v0.6.4: 厳密モードで膨張ボックスへ上乗せする安全マージン
     * (軸膨張メトリクスと正確な OBB 判定の角部での近似差の補償)。
     * v0.6.5: 近接ポーズ補正 (correctCloseSegments) では使わない。
     * 面吸着脱出は角を斜めに回り込まないため近似差の出方が違い、
     * ハーネスが正確な SAT メトリクスで直接検証する。 */
    private static final double STRICT_EXPAND_INFLATE = 0.03;
    // ------------------------------------------------------------------
    // v0.6.7: 侵入禁止シェル (keep-out shell)。近接ポーズの補正思想を
    // v0.6.6 までの「変位上限つき最適化 (辞書順ソルバー)」から
    // 「硬いクランプ」へ差し替えた。本人の設計判断 (2026-12-10):
    // このプロジェクトは統合版プレイヤーに動きを「見せる」ことが
    // 目的で、見た目の綺麗さは位置の正確さに優先する。貫通は最適化
    // で交渉するのではなく、胴体の周りに数値上の上限 (侵入禁止
    // シェル) を置いて、腕がそこへ入ること自体を禁止する。
    // シェル = 防具込み胴体ボックスを shellMargin だけ膨らませた
    // もの。近接ポーズでは実効手ターゲットをシェル表面へ射影する
    // (表面に沿った滑りは自由、総変位の上限は無い)。実手が胸を
    // 押せば描画手は表面に止まって沿って動き、沈むことはない。
    // ------------------------------------------------------------------
    /** v0.6.7: config の keepout-shell-margin が無い場合の既定値 (m)。
     * ハーネス (local-test/IkHarness.java) の SHELL 既定値と一致させる。
     * 0.02 は描画上の数値誤差・防具の見かけの厚みを吸収しつつ、
     * 「浮いている」とは見えない範囲に置いた。実機の感触で
     * config から調整できる (リビルド不要)。 */
    private static final double DEFAULT_KEEPOUT_SHELL_MARGIN = 0.02;
    /** v0.6.7: シェルクランプの反復上限。MTV 射影は各反復で最悪の
     * 重なりを単調に減らすため通常は数回で表面へ収束する。角部で
     * 脱出軸が入れ替わるケースの往復に備えた上限で、上限まで
     * 使っても収束しなければ反復中の最良姿勢 (シェル重なり最小、
     * 次いで実ボックス重なり最小) を返す。 */
    private static final int SHELL_CLAMP_MAX_ITERS = 40;
    /** v0.6.5: 近接補正の適用量が 1 更新で変化できる上限 (m)。
     * 補正の急な入り切りで前腕フレームが跳ぶのを防ぐ時間方向の
     * スルーレート。保持ポーズでは数更新で完全な補正に収束する。
     * v0.6.7 でもシェルクランプの適用側にそのまま使う。 */
    private static final double CLOSE_CORR_RATE = 0.035;
    /**
     * v0.6.5: 手ターゲットが胴体ボックスの側面・上面・前面からこの
     * 距離以内にあれば「体の側面に沿った近接」とみなす閾値 (m)。
     * 背面・下面からの接近は数えない (frontDist と同じ方針)。
     * 気をつけ姿勢の腕上げは手が体の側面に沿って上昇するため、
     * 前面矩形だけを見る v0.6.4 の判定では上昇の途中が抜けていた。
     */
    private static final double SIDE_STRICT_DIST = 0.07;
    /**
     * v0.6.5: 側面近接が発動する最小の肘屈曲 (度、補正前の du/df から
     * 測る)。腕の下ろし (吊り下げ) や T ポーズは屈曲がほぼ 0 のため、
     * 側面に手が近いだけでは近接扱いしない。気をつけの腕上げは
     * 上昇の初期から屈曲が付く。
     */
    private static final double SIDE_STRICT_MIN_FLEX_DEG = 25.0;
    /**
     * v0.6.6: 「上・背側横切り」近接の発動に必要な最小の肘屈曲 (度)。
     * 側面近接と同じ値を使う: まっすぐ伸ばした腕 (吊り下げ・真横)
     * は屈曲がほぼ 0 で、手が上・背側にあっても近接扱いしない。
     */
    private static final double TOPBACK_MIN_FLEX_DEG = 25.0;
    /** セグメント押し出しの 1 回の移動量と反復上限、累積移動量の上限。
     * 累積上限は「経路長」基準: 反対側の胸タッチでは脱出方向が +z と +x に
     * 入れ替わりながら肘が表面を回り込むため、正味の変位 (~0.2m) より
     * 経路が長くなる。暴走防止の安全弁として正味変位の倍程度に置く。 */
    private static final double SEGMENT_PUSH_STEP = 0.02;
    private static final int SEGMENT_PUSH_MAX_ITERS = 64;
    private static final double SEGMENT_PUSH_MAX_TRAVEL = 0.80;
    /** セグメント-ボックス距離のサンプル数 (最深点の特定用)。 */
    private static final int SEGMENT_SAMPLES = 24;

    // ------------------------------------------------------------------
    // v0.6.3: 手首ツイストの連動 (ワークストリーム A)
    // v0.6.4: 駆動源と目標を変更した。駆動源は VSE メタデータの .rot
    // ではなく VivePlayer.getBodyPartOrientation の実回転 (反射)。
    // 目標はコントローラ +X 軸 (ヒンジ軸) の df 垂直成分で、IK 前腕
    // フレームの X 軸をそれへ一致させる (VRChat 式)。基準は IK フレーム
    // 自身の X 軸で、コントローラのヒンジ軸がフレーム X に一致するとき
    // ツイスト 0 (= v0.6.2 の挙動)。適用量はアンラップ + 1更新あたりの
    // 上限で連続化し、解剖学アンカーが担う自己反転防止はベースフレーム
    // 側に残るため、意図的なひねりと勝手な反転が競合しない。
    // ------------------------------------------------------------------
    /** ツイスト適用量の 1 更新あたりの上限 (度)。手首の動きは速いため
     * フレーム補正 (10°) より大きく取る。10Hz 更新で最大 300 度/秒。 */
    private static final double TWIST_MAX_STEP_DEG = 30.0;
    /** ツイスト適用量の絶対上限 (度)。±180 のラップ特異点を避ける。 */
    private static final double TWIST_MAX_DEG = 175.0;
    /** コントローラ +X 軸の df 垂直成分の長さがこれ未満ならツイストは不定として保持する。 */
    private static final double TWIST_MIN_UP_PROJ = 0.15;

    // ------------------------------------------------------------------
    // Stage 3 (S3-2, v0.7.0): 脚モーション層の定数。
    // 骨の長さはパックのジオメトリのピボット間距離: 股関節ピボット
    // y=12px -> 膝ピボット y=6px = 6px = 0.375m (大腿)、膝 -> 足元
    // y=0 = 0.375m (脛)。股関節ピボットは足元 +0.75m、中心線から
    // ±2px = ±0.125m。
    // ------------------------------------------------------------------
    private static final double LEG_THIGH_LENGTH = 0.375;
    private static final double LEG_SHIN_LENGTH = 0.375;
    /** 描画される股関節ピボットの高さ (ジオメトリの脚ピボット y=12px)。 */
    private static final double LEG_HIP_PIVOT_HEIGHT = 0.75;
    /** 描画される股関節ピボットの体の中心線からの距離 (ジオメトリ |x| = 2px)。 */
    private static final double LEG_HIP_PIVOT_OUT = 0.125;
    /** 膝の最大屈曲角 (解剖学的クランプ)。腕の肘 (160°) より浅く取る:
     * 深い屈曲はしゃがみ・着席で 120〜140° 程度が実用域。 */
    private static final double LEG_MAX_FLEX_DEG = 150.0;
    /** 膝平面の法線を信頼できる最小の屈曲角と、寄せブレンドの開始角 (腕と同値)。 */
    private static final double LEG_PLANE_MIN_FLEX_DEG = 15.0;
    private static final double LEG_PLANE_BLEND_START_DEG = 5.0;
    /** デッドゾーンで法線が未確定のときに使う初期値 (体ローカル)。
     * 膝の屈曲 (脛が後方へ折れる) のヒンジ軸は +X (体の右) になる
     * (腕の前方屈曲が -X なのと符号が逆。docs/PROJECT.md の v0.7.0 節)。 */
    private static final double[] LEG_DEFAULT_NORMAL = {1.0, 0.0, 0.0};
    /** 膝ポールベクトル (体ローカル)。膝は前方へ逃がす。外側成分は
     * 脚の左右で符号を反転させる。下方成分は、脚を前へ上げた姿勢で
     * 膝が股→足の線より下へ来る (着席型の折れ方) ためのもの。 */
    private static final double LEG_POLE_OUTWARD = 0.08;
    private static final double LEG_POLE_DOWN = -0.35;
    private static final double LEG_POLE_FORWARD = 1.0;
    /** 実膝データの妥当性ゲート: 実膝が作る屈曲がこの角度を超えて
     * 「前方へ折れる」 (膝の過伸展 = 解剖学的にありえない) 場合は
     * 実膝を棄却してポール IK へ落とす。 */
    private static final double LEG_KNEE_GATE_MIN_FLEX_DEG = 10.0;

    // トラッキングモード (v0.7.0 の検出結果)。脚データの実在レベルで決める
    /** 3点トラッキング (頭+両手のみ): 脚は手続き生成で代用する。 */
    private static final int TRACK_PROC = 0;
    /** FBT (脚のみ): 両足の実位置はあるが膝は無い/不完全: 実足 + ポール IK で膝を推定。 */
    private static final int TRACK_FBT_LEGS = 1;
    /** FBT (関節あり): 両足 + 両膝の実データが揃っている: 実データをそのまま使う。 */
    private static final int TRACK_FBT_JOINTS = 2;
    /** モード昇格に必要な候補の継続 (tick)。設計判断: 安定 0.3 秒で実データへ。 */
    private static final int TRACK_UPGRADE_TICKS = 6;
    /** モード降格に必要な候補の継続 (tick)。設計判断: 欠損 0.5 秒で代用へ。 */
    private static final int TRACK_DOWNGRADE_TICKS = 10;
    /** モード切替時のクロスフェード長 (tick)。設計判断: 0.2〜0.3 秒。 */
    private static final int TRACK_FADE_TICKS = 5;

    /** Stage 3 (S3-1): 1本の腕の IK 状態。角度は度 (Euler XYZ の並びで格納)。 */
    private static final class ArmIkState {
        float[] upperDeg; // 上腕: 体フレームでの絶対 Euler
        float[] foreDeg;  // 前腕: 上腕からの相対 Euler
        // v0.6.1: 上腕フレームのローカル X 軸 (体ローカル、du に垂直な単位
        // ベクトル) と前フレームの上腕方向。フレームを前フレームから平行
        // 輸送して連続性を保つために保持する。未初期化なら null
        double[] frameX;
        double[] prevDu;
        // v0.6.3: 適用中の手首ツイスト (度、アンラップ済み連続値)
        double twistDeg;
        boolean twistInit;
        // v0.6.5: 近接補正のラッチ。一度近接経路に入ったら、腕の両
        // セグメントが胴体ボックスから完全に離れる (両経路とも無補正
        // になる領域) までは近接経路に留まる。境界で経路が切り替わる
        // と解が不連続になり、フレームが大きく跳ぶため (実測: 気をつけ
        // 上昇スイープのジッタ条件で 42 度のロール跳び)
        boolean closeLatched;
        // v0.6.5: 前回更新で適用した近接補正の変位ベクトル (肘・手、
        // 体ローカル)。補正適用量のスルーレート制限に使う。
        // 近接経路を通らなかった更新では null に戻す
        double[] prevCorrE;
        double[] prevCorrH;
        // v0.6.3: ikdebug キャプチャ用の最終解 (体ローカル、肩原点)
        double[] dbgH;      // 入力の手位置
        double[] dbgAnchor; // 描画アンカーオフセット
        double[] dbgDu;     // 解いた上腕方向
        double[] dbgDf;     // 解いた前腕方向
        double[] dbgElbow;  // 補正後の肘位置
        double[] dbgHand;   // 補正後の実効手位置
        double dbgFlex;     // 屈曲角 (度)
        double dbgTwist;    // 適用したツイスト (度)
        double dbgGrow;     // この解で使った torsoGrow (防具マージン)
        double[] dbgCtrlX;  // v0.6.4: ツイスト駆動に使ったコントローラ +X 軸 (体ローカル、無ければ null)
        boolean dbgElbowGated; // v0.6.6: 実肘入力が妥当性ゲートで棄却されたか
        double dbgShellPen;    // v0.6.7: 近接解のシェルに対する重なり (<=0 で侵入なし)
        double dbgShellRealPen; // v0.6.7: 近接解の実ボックスに対する重なり (<=0 で貫通なし)
    }

    /** Stage 3 (S3-2, v0.7.0): 1本の脚の IK 状態。角度は度。 */
    private static final class LegIkState {
        float[] thighDeg; // 大腿: 体フレームでの絶対 Euler
        float[] shinDeg;  // 脛: 大腿からの相対 Euler
        // フレーム連続化用 (腕の solveFrameX と同じ平行輸送方式)
        double[] frameX;
        double[] prevDu;
        // 最終解 (体ローカル、股関節ピボット原点)。クロスフェードと ikdebug 用
        double[] outDu;   // 解いた大腿方向
        double[] outDf;   // 解いた脛方向
        double[] dbgFoot; // 入力の足ターゲット
        double[] dbgKnee; // 解いた膝位置
        double dbgFlex;   // 膝の屈曲角 (度)
        int dbgSource;    // 足ターゲットの由来: TRACK_* と同じ値
        boolean dbgKneeGated; // 実膝が妥当性ゲートで棄却されたか
    }

    /** v0.7.0: プレイヤーごとの脚モーション状態 (検出・歩行・しゃがみ)。 */
    private static final class LegMotionState {
        // --- トラッキングモード検出 (ヒステリシス + クロスフェード) ---
        int mode = TRACK_PROC;      // 現在の実効モード
        int candMode = TRACK_PROC;  // 候補モード
        int candTicks = 0;          // 候補が連続している経過 tick
        int fadeTicks = TRACK_FADE_TICKS; // 切替後の経過 tick (fade 完了で FADE_TICKS)
        int prevMode = TRACK_PROC;  // 切替前のモード (クロスフェードの始点側)
        int rawLevel = TRACK_PROC;  // 直近の更新で観測した生データレベル
        String fbtModeLabel;        // VSE の FBTMode 名 (反射取得。取れなければ null)
        // クロスフェード用: 前回出力した脚ごとの (du, df)
        double[] prevDuR, prevDfR, prevDuL, prevDfL;
        // --- 歩行生成 ---
        final Gait gait = new Gait();
        double[] prevPlayerPos;     // 前回更新時のプレイヤー位置 (x, y, z)
        int prevTick = -1;          // 前回更新時の tickCounter
        // --- しゃがみ (スタンド下降) ---
        double eyeBaseline;         // 足元から測った目の高さの基準 (最大値の緩やかな忘却つき)
        boolean baselineInit;
        double crouchDrop;          // 現在適用中のスタンド下降量 (m、平滑化済み)
        double crouchAmt;           // しゃがみ度 0..1 (歩行生成の入力用)
        // クロスフェード計算用の使い回し (由来ごとの解を一時的に解く)
        final LegIkState scratchR = new LegIkState();
        final LegIkState scratchL = new LegIkState();
    }

    // ------------------------------------------------------------------
    // v0.7.0: 手続き歩行ジェネレータ (3点トラッキング向け)。
    // Bukkit 非依存の純粋な状態機械として実装し、ハーネスから直接
    // 駆動できるようにしてある。入力は体ローカル水平速度・この更新で
    // 移動した水平距離・各種状態フラグ・股関節高さ。出力は股関節中心
    // フレーム (x=右, y=上, z=前、原点は体の中心線上の股関節高さ)
    // での左右の足ターゲット。
    //
    // 歩行の位相は「移動距離」で進める (docs/stage3-design.md の決定:
    // 位相は移動距離で進め、振幅は速度でスケール)。振幅 (足の前後幅)
    // は歩幅から a = strideLen / (2π) と決める: 正弦波近似で接地期の
    // 足裏速度が体の前進速度と一致し、足滑りが最小になる条件。
    // 状態遷移 (歩行/空中/遊泳/騎乗/飛行) は各レジームのターゲットを
    // 平滑化したブレンド係数で重ね、位相はリセットしないため、
    // 遷移で足が跳ぶことはない。
    // ------------------------------------------------------------------
    private static final class Gait {
        double phase;      // 歩行位相 (rad)。右脚が位相 0、左脚は π ずらす
        double speedSm;    // 平滑化した水平速度 (m/s)
        double ampSm;      // 歩行振幅のエンベロープ 0..1
        double airSm;      // 空中レジームのブレンド 0..1
        double swimSm;     // 遊泳レジームのブレンド 0..1
        double rideSm;     // 騎乗レジームのブレンド 0..1
        double flySm;      // 飛行/滑空レジームのブレンド 0..1
        double idleTime;   // 静止継続時間 (秒)。重心移動の位相に使う
        double dirX = 0.0, dirZ = 1.0; // 平滑化した移動方向 (体ローカル水平、未正規化)
        double lastDirX = 0.0, lastDirZ = 1.0; // 最後に確定した単位移動方向
        double swimPhase;  // 遊泳キックの位相 (rad)。時間で進める

        /** 指数平滑の1ステップ (dt 依存、更新周期に依存しない形)。 */
        private static double approach(double cur, double target, double dt, double tau) {
            if (dt <= 0.0) {
                return cur;
            }
            double k = 1.0 - Math.exp(-dt / tau);
            return cur + (target - cur) * k;
        }

        private static double[] lerp3(double[] a, double[] b, double t) {
            return new double[]{
                    a[0] + (b[0] - a[0]) * t,
                    a[1] + (b[1] - a[1]) * t,
                    a[2] + (b[2] - a[2]) * t};
        }

        /**
         * 1更新分の足ターゲットを返す。戻り値は {右足, 左足} で、
         * 各要素は股関節中心フレームの (x, y, z)。y は股関節ピボット
         * からの相対値 (接地 = -hipHeight)。
         */
        double[][] update(double dtSec, double velX, double velZ, double distStep,
                          boolean onGround, boolean inWater, boolean swimming,
                          boolean crouching, double crouchAmt,
                          boolean flying, boolean gliding, boolean riding,
                          double hipHeight) {
            double dt = Math.max(0.001, Math.min(0.25, dtSec));
            double speed = Math.hypot(velX, velZ);
            speedSm = approach(speedSm, speed, dt, 0.12);
            // 移動方向 (速度がほぼ 0 の間は前回を保持し、反転で足が跳ばないようにする)。
            // 注意: lerp 後に再正規化すると、180度反転時にベクトルが原点を
            // 越えられず元の向きへ吸着してしまう (v0.7.0 ハーネスで検出)。
            // 生の lerp 値を保持し、単位方向は使用側で「十分な大きさが
            // ある時だけ」更新する (lastDirX/Z)。
            if (speed > 0.25) {
                double inv = 1.0 / speed;
                double k = 1.0 - Math.exp(-dt / 0.15);
                dirX += (velX * inv - dirX) * k;
                dirZ += (velZ * inv - dirZ) * k;
                double dl = Math.hypot(dirX, dirZ);
                if (dl > 0.05) {
                    lastDirX = dirX / dl;
                    lastDirZ = dirZ / dl;
                }
            }
            boolean wading = inWater && onGround && !swimming;
            boolean gaitActive = onGround && !riding && !flying && !gliding;
            // --- 歩行位相と振幅 ---
            double strideLen = clamp(0.45 + 0.30 * speedSm, 0.6, 2.3);
            if (gaitActive && distStep < 2.0) {
                // テレポート級の移動 (1更新で 2m 超) では位相を進めない (設計判断)
                phase += 2.0 * Math.PI * distStep / strideLen;
            }
            double ampTarget = 0.0;
            if (gaitActive) {
                ampTarget = speedSm < 0.15 ? 0.0 : clamp(speedSm / 1.2, 0.0, 1.0);
                if (wading) {
                    ampTarget *= 0.6;
                }
                if (crouching) {
                    ampTarget *= 1.0 - 0.5 * clamp(crouchAmt, 0.0, 1.0);
                }
            }
            ampSm = approach(ampSm, ampTarget, dt, ampTarget > ampSm ? 0.18 : 0.30);
            // --- レジームブレンド ---
            airSm = approach(airSm, (!onGround && !inWater && !swimming && !riding
                    && !flying && !gliding) ? 1.0 : 0.0, dt, 0.12);
            swimSm = approach(swimSm, swimming ? 1.0 : 0.0, dt, 0.25);
            rideSm = approach(rideSm, riding ? 1.0 : 0.0, dt, 0.20);
            flySm = approach(flySm, (flying || gliding) && !riding ? 1.0 : 0.0, dt, 0.20);
            if (ampSm > 0.02) {
                idleTime = 0.0;
            } else {
                idleTime += dt;
            }
            if (swimming) {
                swimPhase += dt * 9.0;
            }

            double[][] out = new double[2][];
            for (int leg = 0; leg < 2; leg++) {
                double side = leg == 0 ? 1.0 : -1.0; // 0 = 右 (+x), 1 = 左
                double off = leg == 0 ? 0.0 : Math.PI;
                double baseX = side * (LEG_HIP_PIVOT_OUT + 0.03 * clamp(crouchAmt, 0.0, 1.0));
                // --- 地上歩行ターゲット (静止時はアイドルの重心移動を含む) ---
                double th = phase + off;
                double swing = -(strideLen / (2.0 * Math.PI)) * ampSm * Math.sin(th);
                double liftAmp = (0.04 + 0.035 * speedSm) * ampSm * (wading ? 0.7 : 1.0);
                double lift = liftAmp * Math.pow(Math.max(0.0, -Math.cos(th)), 0.75);
                double swayX = Math.sin(idleTime * (2.0 * Math.PI / 4.5)) * 0.012;
                double swayZ = Math.sin(idleTime * (2.0 * Math.PI / 9.0)) * 0.006;
                double[] ground = {
                        baseX + lastDirX * swing + (ampSm < 0.02 ? swayX : 0.0),
                        -hipHeight + lift,
                        lastDirZ * swing + (ampSm < 0.02 ? swayZ : 0.0)};
                // --- 空中: 脚は少し後ろへ垂れ、膝が軽く曲がる ---
                double[] air = {
                        baseX,
                        -hipHeight + 0.12 + 0.03 * Math.sin(idleTime * 1.7 + off),
                        -0.10};
                // --- 遊泳: フラッターキック (交互のシザーキック) ---
                double sth = swimPhase + off;
                double[] swim = {
                        baseX,
                        -hipHeight + 0.22 + 0.07 * Math.sin(sth + 1.2),
                        0.15 * Math.sin(sth)};
                // --- 騎乗: 着席ポーズ (大腿が前、脛は下) ---
                double[] ride = {baseX, -hipHeight + 0.34, 0.30};
                // --- 飛行/滑空: 脚は後ろへまっすぐ垂らす ---
                double[] fly = {baseX, -hipHeight + 0.05, -0.14};
                double[] t = ground;
                t = lerp3(t, air, airSm);
                t = lerp3(t, swim, swimSm);
                t = lerp3(t, ride, rideSm);
                t = lerp3(t, fly, flySm);
                out[leg] = t;
            }
            return out;
        }
    }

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
        armIkRight.clear();
        armIkLeft.clear();
        legIkRight.clear();
        legIkLeft.clear();
        legMotion.clear();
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
        ikDebugArmed.remove(ownerId);
        ikDebugLast.remove(ownerId);
        armIkRight.remove(ownerId);
        armIkLeft.remove(ownerId);
        legIkRight.remove(ownerId);
        legIkLeft.remove(ownerId);
        legMotion.remove(ownerId);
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

    /**
     * VSE の "<part>.rot" クォータニオン {w, x, y, z} (ワールド空間) を返す。
     * 無ければ null。格納形式の揺れ (float[] / double[] / List) を吸収する。
     */
    private float[] bodyPartRot(Player player, String part) {
        Object v = vseMeta(player, part + ".rot");
        if (v instanceof float[]) {
            return (float[]) v;
        }
        if (v instanceof double[]) {
            double[] d = (double[]) v;
            if (d.length < 4) {
                return null;
            }
            return new float[]{(float) d[0], (float) d[1], (float) d[2], (float) d[3]};
        }
        if (v instanceof List) {
            List<?> list = (List<?>) v;
            if (list.size() < 4) {
                return null;
            }
            float[] q = new float[4];
            for (int i = 0; i < 4; i++) {
                if (!(list.get(i) instanceof Number)) {
                    return null;
                }
                q[i] = ((Number) list.get(i)).floatValue();
            }
            return q;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // v0.6.4: 部位ごとの実回転 (VivePlayer.getBodyPartOrientation の反射)
    //
    // VSE のメタデータ "<hand>.rot" は部位によらず常に頭のクォータニオン
    // を返す (ikdebug 実測 + VSE ソース確認: MetadataHelper の .rot
    // callable は VivePlayer だけを受け取り HEAD 固定で読む)。部位ごとの
    // 実回転は org.vivecraft.ViveMain.getVivePlayer(UUID) ->
    // VivePlayer.getBodyPartOrientation(VRBodyPart) でのみ取れるため、
    // Floodgate と同じ反射方式で引く。解決は初回だけ行い、失敗したら
    // 一度だけ警告して以降は null (ツイスト連動なし = v0.6.2 挙動)。
    // 解剖学的な右手に対応する部位は VSE 本体のメタデータ規約どおり:
    // 右手 = lefthanded でなければ MAIN_HAND、そうでなければ OFF_HAND。
    // 注意: VSE 側の仕様で、座位モードでは全ての部位が MAIN_HAND の
    // 回転にフォールバックする (立位ルームスケールでは両手とも実回転)。
    // ------------------------------------------------------------------
    private static volatile boolean vseOrientResolved;
    private static volatile java.lang.reflect.Method vseGetVivePlayerM;
    private static volatile java.lang.reflect.Method vseGetOrientationM;
    private static volatile java.lang.reflect.Method vseQuatWM;
    private static volatile java.lang.reflect.Method vseQuatXM;
    private static volatile java.lang.reflect.Method vseQuatYM;
    private static volatile java.lang.reflect.Method vseQuatZM;
    private static volatile Object vsePartMainHand;
    private static volatile Object vsePartOffHand;
    private static volatile Class<?> vsePartClass;
    private boolean vseOrientWarned;

    private static boolean resolveVseOrientation() {
        if (vseOrientResolved) {
            return vseGetVivePlayerM != null;
        }
        synchronized (ViveBridge.class) {
            if (vseOrientResolved) {
                return vseGetVivePlayerM != null;
            }
            vseOrientResolved = true;
            try {
                Class<?> viveMain = Class.forName("org.vivecraft.ViveMain");
                vseGetVivePlayerM = viveMain.getMethod("getVivePlayer", UUID.class);
                Class<?> partCls = Class.forName("org.vivecraft.api.data.VRBodyPart");
                vsePartClass = partCls;
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object main = Enum.valueOf((Class<Enum>) partCls, "MAIN_HAND");
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object off = Enum.valueOf((Class<Enum>) partCls, "OFF_HAND");
                vsePartMainHand = main;
                vsePartOffHand = off;
                // getBodyPartOrientation は VivePlayer 実装クラス側で解決する
                // (初回の実呼び出し時に、返ってきたオブジェクトの型で引く)
                Class<?> quatCls = Class.forName("org.joml.Quaternionfc");
                vseQuatWM = quatCls.getMethod("w");
                vseQuatXM = quatCls.getMethod("x");
                vseQuatYM = quatCls.getMethod("y");
                vseQuatZM = quatCls.getMethod("z");
                return true;
            } catch (Throwable t) {
                vseGetVivePlayerM = null;
                return false;
            }
        }
    }

    /**
     * 指定した腕の実回転クォータニオン {w, x, y, z} (ワールド空間) を
     * VSE の VivePlayer から反射で返す。取れなければ null。
     */
    private float[] vseHandOrientation(Player player, boolean rightArm) {
        if (!resolveVseOrientation()) {
            return null;
        }
        try {
            Object vivePlayer = vseGetVivePlayerM.invoke(null, player.getUniqueId());
            if (vivePlayer == null) {
                return null;
            }
            Object leftHanded = vseMeta(player, "lefthanded");
            boolean lefty = leftHanded instanceof Boolean && (Boolean) leftHanded;
            boolean mainHand = rightArm != lefty;
            if (vseGetOrientationM == null) {
                synchronized (ViveBridge.class) {
                    if (vseGetOrientationM == null) {
                        vseGetOrientationM = vivePlayer.getClass()
                                .getMethod("getBodyPartOrientation", vsePartClass);
                    }
                }
            }
            Object q = vseGetOrientationM.invoke(vivePlayer,
                    mainHand ? vsePartMainHand : vsePartOffHand);
            if (q == null) {
                return null;
            }
            return new float[]{
                    ((Number) vseQuatWM.invoke(q)).floatValue(),
                    ((Number) vseQuatXM.invoke(q)).floatValue(),
                    ((Number) vseQuatYM.invoke(q)).floatValue(),
                    ((Number) vseQuatZM.invoke(q)).floatValue()};
        } catch (Throwable t) {
            if (!vseOrientWarned) {
                vseOrientWarned = true;
                getLogger().warning("VSE の手の実回転の取得に失敗しました (ツイスト連動は無効): " + t);
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // v0.7.0: VSE のトラッキングモード (FBTMode) の反射取得。
    // VivePlayer.vrPlayerState() -> VrPlayerState.fbtMode (enum) を引く。
    // 値域は ARMS_ONLY / ARMS_LEGS / WITH_JOINTS (VSE 1.3.17 の実 jar を
    // javap で確認済み)。脚データの実在判定そのものはメタデータの有無で
    // 行い、こちらは status / ikdebug へ出すラベル専用。失敗したら
    // 一度だけ警告して以降は null (= ラベル不明。検出はメタデータで継続)。
    // ------------------------------------------------------------------
    private static volatile java.lang.reflect.Method vseGetStateM;
    private static volatile java.lang.reflect.Field vseFbtModeF;
    private static volatile boolean vseStateResolved;
    private boolean vseStateWarned;

    /** VSE の FBTMode 名を返す。取れなければ null。 */
    private String vseFbtModeLabel(Player player) {
        if (!resolveVseOrientation()) {
            return null;
        }
        try {
            Object vivePlayer = vseGetVivePlayerM.invoke(null, player.getUniqueId());
            if (vivePlayer == null) {
                return null;
            }
            if (!vseStateResolved) {
                synchronized (ViveBridge.class) {
                    if (!vseStateResolved) {
                        vseStateResolved = true;
                        try {
                            vseGetStateM = vivePlayer.getClass().getMethod("vrPlayerState");
                            Object state = vseGetStateM.invoke(vivePlayer);
                            if (state != null) {
                                vseFbtModeF = state.getClass().getField("fbtMode");
                            }
                        } catch (Throwable t) {
                            vseGetStateM = null;
                            vseFbtModeF = null;
                        }
                    }
                }
            }
            if (vseGetStateM == null || vseFbtModeF == null) {
                return null;
            }
            Object state = vseGetStateM.invoke(vivePlayer);
            if (state == null) {
                return null;
            }
            Object mode = vseFbtModeF.get(state);
            return mode != null ? mode.toString() : null;
        } catch (Throwable t) {
            if (!vseStateWarned) {
                vseStateWarned = true;
                getLogger().warning("VSE の FBTMode の取得に失敗しました (ラベル表示のみ無効): " + t);
            }
            return null;
        }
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
            armIkRight.remove(entry.getKey());
            armIkLeft.remove(entry.getKey());
            legIkRight.remove(entry.getKey());
            legIkLeft.remove(entry.getKey());
            legMotion.remove(entry.getKey());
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
                // デモモードでは肘IKを使わない (デモポーズをそのまま送るため状態を捨てる)
                armIkRight.remove(player.getUniqueId());
                armIkLeft.remove(player.getUniqueId());
                // 脚モーション層もデモでは使わない (デモポーズは防具立て側で完結する)
                legIkRight.remove(player.getUniqueId());
                legIkLeft.remove(player.getUniqueId());
                legMotion.remove(player.getUniqueId());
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
        // v0.7.0: 脚モーション層が有効な間は、物理しゃがみ (目の高さの
        // 低下) とスニークを検出してマネキン全体を下げる。脚だけを
        // 曲げる代用と違い、頭・胴・腕も一緒に下がるため本物の
        // しゃがみに見える。脚は下がった股関節から実床へ IK で届かせ、
        // 膝が自然に曲がる。腕の描画アンカーは下げた後の base から
        // 復元するため、腕の計算系と描画は一致したままになる
        LegMotionState legMs = null;
        int legElapsed = Math.max(1, getConfig().getInt("update-interval-ticks", 2));
        if (getConfig().getBoolean("leg-motion-layer", true)) {
            legMs = legMotion.computeIfAbsent(player.getUniqueId(), id -> new LegMotionState());
            if (legMs.prevTick >= 0) {
                legElapsed = Math.max(1, tickCounter - legMs.prevTick);
            }
            double drop = updateCrouchDrop(player, legMs, headLoc, legElapsed);
            if (drop > 0.0) {
                base.setY(base.getY() - drop);
            }
        }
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
        // v0.6.3: 描画アンカーの復元に足元位置を使う。.rot は v0.6.4 以降
        // ikdebug での比較記録専用 (実回転は updateArmIk 内で反射取得する)
        Location feet = player.getLocation();
        float[] rightRot = bodyPartRot(player, "righthand");
        float[] leftRot = bodyPartRot(player, "lefthand");
        float[] headRot = bodyPartRot(player, "head");
        if (rightHand != null) {
            Location shoulder = shoulderBase.clone().add(right.clone().multiply(0.24));
            stand.setRightArmPose(directionToArmPose(shoulder, rightHand, forward, right));
            // Stage 3 (S3-1): 統合版向けに肘IKを解いて保持する (防具立て自体の
            // ポーズは従来どおり1セグメント。2セグメント化はプロパティ側のみ)
            updateArmIk(player, true, shoulder, rightHand,
                    bodyPartPos(player, "rightelbow"), base, forward, right);
        } else {
            armIkRight.remove(player.getUniqueId());
        }
        if (leftHand != null) {
            Location shoulder = shoulderBase.clone().add(right.clone().multiply(-0.24));
            stand.setLeftArmPose(directionToArmPose(shoulder, leftHand, forward, right));
            updateArmIk(player, false, shoulder, leftHand,
                    bodyPartPos(player, "leftelbow"), base, forward, right);
        } else {
            armIkLeft.remove(player.getUniqueId());
        }
        // v0.6.3: ikdebug のワンショットキャプチャ (コマンドで armed された
        // プレイヤーのみ、次の更新で1回だけ詳細記録を残す)
        if (ikDebugArmed.remove(player.getUniqueId())) {
            String record = buildIkDebugRecord(player, stand, headLoc, headRot, feet, bodyYaw,
                    rightHand, leftHand, rightRot, leftRot);
            ikDebugLast.put(player.getUniqueId(), record);
            getLogger().info(record);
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

        // Stage 3 (S3-2, v0.7.0): 脚モーション層。統合版向けプロパティ
        // (大腿/脛) を、検出したトラッキングモードに応じて実データ
        // (FBT) または手続き生成 (3点) で駆動する。防具立て自体の脚
        // ポーズ (上記) は従来どおりで、2セグメント化はプロパティ側のみ
        if (legMs != null) {
            updateLegMotion(player, legMs, base, forward, right, legElapsed);
        }
    }

    // ------------------------------------------------------------------
    // v0.7.0: しゃがみ検出 (スタンド下降量の決定)。
    // 目の高さ (head.pos の足元からの高さ) の「普段の高さ」を基準として
    // 保持し、そこからの低下分をしゃがみとみなす。基準は最大値を即時
    // 採用しつつ、ゆっくり (0.008m/s) 忘れるため、着席プレイへの移行や
    // セットアップ変更にも追従する。ジャンプでは頭と足が一緒に動くため
    // 目の高さは変わらず、誤検出しない。下を向く動作での頭位置の低下は
    // デッドバンド 0.05m で吸収する。スニークボタンは最低 0.22m の
    // 下降を保証する (バニラのスニーク姿勢に相当)。
    // ------------------------------------------------------------------
    private double updateCrouchDrop(Player player, LegMotionState ms, Location headLoc,
                                    int elapsedTicks) {
        double dtSec = Math.max(1, elapsedTicks) / 20.0;
        double eyeAbove = headLoc.getY() - player.getLocation().getY();
        if (!ms.baselineInit) {
            ms.eyeBaseline = eyeAbove;
            ms.baselineInit = true;
        } else if (eyeAbove > ms.eyeBaseline) {
            ms.eyeBaseline = eyeAbove;
        } else {
            ms.eyeBaseline = Math.max(eyeAbove, ms.eyeBaseline - 0.008 * dtSec);
        }
        double target = clamp(ms.eyeBaseline - eyeAbove - 0.05, 0.0, 0.50);
        if (player.isSneaking()) {
            target = Math.max(target, 0.22);
        }
        if (player.isSwimming() || player.isGliding() || player.isFlying()
                || player.isInsideVehicle()) {
            target = 0.0;
        }
        double delta = clamp(target - ms.crouchDrop, -2.5 * dtSec, 2.0 * dtSec);
        ms.crouchDrop += delta;
        ms.crouchAmt = clamp(ms.crouchDrop / 0.50, 0.0, 1.0);
        return ms.crouchDrop;
    }

    /** ワールド座標の足/膝を、脚ごとの股関節ピボット原点の体ローカルへ写して legDirs を解く。 */
    private static double[][] legDirsFromWorld(Location footW, Location kneeW, Vector hipCenterW,
                                               double sideSign, Vector forward, Vector right,
                                               LegIkState scratch) {
        Vector hipPivotW = hipCenterW.clone()
                .add(right.clone().multiply(sideSign * LEG_HIP_PIVOT_OUT));
        double[] foot = toBodyLocal(footW.toVector().subtract(hipPivotW), forward, right);
        double[] knee = kneeW != null
                ? toBodyLocal(kneeW.toVector().subtract(hipPivotW), forward, right) : null;
        return legDirs(foot, knee, sideSign, scratch);
    }

    /** クロスフェードつきで (du, df) を確定させ、脚 IK 状態へ格納する。 */
    private static void finishLegWithFade(LegIkState st, double[][] src,
                                          double[] prevDu, double[] prevDf, double fade) {
        double[] du = src[0];
        double[] df = src[1];
        if (fade < 1.0 && prevDu != null && prevDf != null) {
            du = vecNorm(vecAdd(vecScale(prevDu, 1.0 - fade), vecScale(du, fade)));
            df = vecNorm(vecAdd(vecScale(prevDf, 1.0 - fade), vecScale(df, fade)));
        }
        finishLegPose(du, df, st);
    }

    // ------------------------------------------------------------------
    // Stage 3 (S3-2, v0.7.0): 脚モーション層の本体。
    // 1) メタデータの有無から脚データの実在レベルを観測し、
    //    ヒステリシス (昇格 0.3 秒 / 降格 0.5 秒) でトラッキング
    //    モードを決める (設計判断: FBT 実データの有効判定は両足+
    //    両膝が全て揃った場合のみ一括で行う)。
    // 2) 実データ (FBT) と手続き生成 (3点) の両方を毎回解き、
    //    モード側を採用する。切替時は 0.25 秒のクロスフェードで
    //    (du, df) を混ぜ、足が跳ばないようにする。実データが
    //    モード確定前に欠けた場合は手続き側へ即座に逃がす。
    // ------------------------------------------------------------------
    private void updateLegMotion(Player player, LegMotionState ms, Location base,
                                 Vector forward, Vector right, int elapsedTicks) {
        double dtSec = Math.max(1, elapsedTicks) / 20.0;
        UUID id = player.getUniqueId();

        Location rightFoot = bodyPartPos(player, "rightfoot");
        Location leftFoot = bodyPartPos(player, "leftfoot");
        Location rightKnee = bodyPartPos(player, "rightknee");
        Location leftKnee = bodyPartPos(player, "leftknee");
        int rawLevel = TRACK_PROC;
        if (rightFoot != null && leftFoot != null) {
            rawLevel = (rightKnee != null && leftKnee != null)
                    ? TRACK_FBT_JOINTS : TRACK_FBT_LEGS;
        }
        ms.rawLevel = rawLevel;
        ms.fbtModeLabel = vseFbtModeLabel(player);

        // --- モード遷移 ---
        ms.fadeTicks = Math.min(TRACK_FADE_TICKS, ms.fadeTicks + Math.max(1, elapsedTicks));
        if (rawLevel == ms.mode) {
            ms.candMode = rawLevel;
            ms.candTicks = 0;
        } else {
            if (rawLevel != ms.candMode) {
                ms.candMode = rawLevel;
                ms.candTicks = 0;
            }
            ms.candTicks += Math.max(1, elapsedTicks);
            int need = rawLevel > ms.mode ? TRACK_UPGRADE_TICKS : TRACK_DOWNGRADE_TICKS;
            if (ms.candTicks >= need) {
                ms.prevMode = ms.mode;
                ms.mode = rawLevel;
                ms.candTicks = 0;
                ms.fadeTicks = 0;
            }
        }

        // --- 実データ (FBT) の解 ---
        Vector hipCenterW = base.toVector().add(new Vector(0, LEG_HIP_PIVOT_HEIGHT, 0));
        double[][] fbtDirsR = null;
        double[][] fbtDirsL = null;
        double[] fbtFootR = null;
        double[] fbtFootL = null;
        boolean fbtGatedR = false;
        boolean fbtGatedL = false;
        if (rawLevel >= TRACK_FBT_LEGS) {
            fbtDirsR = legDirsFromWorld(rightFoot,
                    rawLevel == TRACK_FBT_JOINTS ? rightKnee : null,
                    hipCenterW, 1.0, forward, right, ms.scratchR);
            fbtFootR = ms.scratchR.dbgFoot;
            fbtGatedR = ms.scratchR.dbgKneeGated;
            fbtDirsL = legDirsFromWorld(leftFoot,
                    rawLevel == TRACK_FBT_JOINTS ? leftKnee : null,
                    hipCenterW, -1.0, forward, right, ms.scratchL);
            fbtFootL = ms.scratchL.dbgFoot;
            fbtGatedL = ms.scratchL.dbgKneeGated;
        }

        // --- 手続き生成 (3点) の解 ---
        Vector vel = player.getVelocity();
        double velX = vel.dot(right);
        double velZ = vel.dot(forward);
        Location pl = player.getLocation();
        double distStep = 0.0;
        if (ms.prevPlayerPos != null) {
            distStep = Math.hypot(pl.getX() - ms.prevPlayerPos[0],
                    pl.getZ() - ms.prevPlayerPos[2]);
        }
        ms.prevPlayerPos = new double[]{pl.getX(), pl.getY(), pl.getZ()};
        double[][] targets = ms.gait.update(dtSec, velX, velZ, distStep,
                player.isOnGround(), player.isInWater(), player.isSwimming(),
                player.isSneaking(), ms.crouchAmt,
                player.isFlying(), player.isGliding(), player.isInsideVehicle(),
                LEG_HIP_PIVOT_HEIGHT - ms.crouchDrop);
        double[] procFootR = {targets[0][0] - LEG_HIP_PIVOT_OUT, targets[0][1], targets[0][2]};
        double[] procFootL = {targets[1][0] + LEG_HIP_PIVOT_OUT, targets[1][1], targets[1][2]};
        double[][] procDirsR = legDirs(procFootR, null, 1.0, ms.scratchR);
        double[][] procDirsL = legDirs(procFootL, null, -1.0, ms.scratchL);

        // --- 採用とクロスフェード ---
        boolean useFbt = ms.mode >= TRACK_FBT_LEGS && fbtDirsR != null && fbtDirsL != null;
        double fade = ms.fadeTicks >= TRACK_FADE_TICKS
                ? 1.0 : ms.fadeTicks / (double) TRACK_FADE_TICKS;
        LegIkState stR = legIkRight.computeIfAbsent(id, k -> new LegIkState());
        LegIkState stL = legIkLeft.computeIfAbsent(id, k -> new LegIkState());
        finishLegWithFade(stR, useFbt ? fbtDirsR : procDirsR, ms.prevDuR, ms.prevDfR, fade);
        finishLegWithFade(stL, useFbt ? fbtDirsL : procDirsL, ms.prevDuL, ms.prevDfL, fade);
        ms.prevDuR = stR.outDu;
        ms.prevDfR = stR.outDf;
        ms.prevDuL = stL.outDu;
        ms.prevDfL = stL.outDf;
        int srcMode = useFbt ? ms.mode : TRACK_PROC;
        stR.dbgSource = srcMode;
        stL.dbgSource = srcMode;
        stR.dbgFoot = useFbt ? fbtFootR : procFootR;
        stL.dbgFoot = useFbt ? fbtFootL : procFootL;
        stR.dbgKneeGated = useFbt && fbtGatedR;
        stL.dbgKneeGated = useFbt && fbtGatedL;
        ms.prevTick = tickCounter;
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
    // 腕は Stage 3 (S3-1) の肘IK結果があればそちらを優先し、無ければ防具立て
    // ポーズの1セグメント近似 + 前腕 0 に落ちる。すねは Stage 3 の後段
    // (S3-2) までは 0。胴は防具立ての BodyPose をそのまま使う (現状は常に 0 で、
    // 体の向きはエンティティ自体の回転として別途届く)。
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
        // 腕は v0.5.1 のねじれ除去変換を通す (下記 armSwingDegrees 参照)。
        // Stage 3 (S3-1, v0.6.0): 肘IKの結果がある腕はそちらで上書きする
        // (上腕 = 肩->肘方向の体フレーム絶対回転、前腕 = 上腕からの相対回転)
        float[] rArmDeg = armSwingDegrees(rArm);
        v[5] = rArmDeg[0];
        v[6] = rArmDeg[1];
        v[7] = rArmDeg[2];
        // vb_rfore_* (8..10) は IK が無い間は 0 (Stage 2 の1セグメント表示にフォールバック)
        float[] lArmDeg = armSwingDegrees(lArm);
        v[11] = lArmDeg[0];
        v[12] = lArmDeg[1];
        v[13] = lArmDeg[2];
        // vb_lfore_* (14..16) は IK が無い間は 0
        UUID ownerId = ownerOfStand(stand);
        if (ownerId != null) {
            ArmIkState rIk = armIkRight.get(ownerId);
            if (rIk != null && rIk.upperDeg != null && rIk.foreDeg != null) {
                v[5] = rIk.upperDeg[0];
                v[6] = rIk.upperDeg[1];
                v[7] = rIk.upperDeg[2];
                v[8] = rIk.foreDeg[0];
                v[9] = rIk.foreDeg[1];
                v[10] = rIk.foreDeg[2];
            }
            ArmIkState lIk = armIkLeft.get(ownerId);
            if (lIk != null && lIk.upperDeg != null && lIk.foreDeg != null) {
                v[11] = lIk.upperDeg[0];
                v[12] = lIk.upperDeg[1];
                v[13] = lIk.upperDeg[2];
                v[14] = lIk.foreDeg[0];
                v[15] = lIk.foreDeg[1];
                v[16] = lIk.foreDeg[2];
            }
        }
        v[17] = degrees(rLeg.getX());
        v[18] = degrees(rLeg.getY());
        v[19] = degrees(rLeg.getZ());
        // vb_rshin_* (20..22) は 0
        v[23] = degrees(lLeg.getX());
        v[24] = degrees(lLeg.getY());
        v[25] = degrees(lLeg.getZ());
        // vb_lshin_* (26..28) は 0
        // Stage 3 (S3-2, v0.7.0): 脚モーション層の結果があればそちらで上書きする
        // (大腿 = 股関節->膝方向の体フレーム絶対回転、脛 = 大腿からの相対回転)
        if (ownerId != null) {
            LegIkState rLegIk = legIkRight.get(ownerId);
            if (rLegIk != null && rLegIk.thighDeg != null && rLegIk.shinDeg != null) {
                v[17] = rLegIk.thighDeg[0];
                v[18] = rLegIk.thighDeg[1];
                v[19] = rLegIk.thighDeg[2];
                v[20] = rLegIk.shinDeg[0];
                v[21] = rLegIk.shinDeg[1];
                v[22] = rLegIk.shinDeg[2];
            }
            LegIkState lLegIk = legIkLeft.get(ownerId);
            if (lLegIk != null && lLegIk.thighDeg != null && lLegIk.shinDeg != null) {
                v[23] = lLegIk.thighDeg[0];
                v[24] = lLegIk.thighDeg[1];
                v[25] = lLegIk.thighDeg[2];
                v[26] = lLegIk.shinDeg[0];
                v[27] = lLegIk.shinDeg[1];
                v[28] = lLegIk.shinDeg[2];
            }
        }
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

    // ------------------------------------------------------------------
    // Stage 3 (S3-1, v0.6.0 / v0.6.1): 肘の2ボーン化
    // 設計は docs/stage3-design.md。計算はすべて体ローカル座標
    // (x=右, y=上, z=前、肩を原点) で行い、回転は行列で合成して最後に
    // 1回だけ Euler (Rz・Ry・Rx、armSwingDegrees と同じ分解) へ変換する。
    //
    // 入力の優先順位:
    //   1. VSE の肘メタデータ (rightelbow.pos 等) がある場合 (FBT) は実位置を使う
    //   2. 無い場合 (非FBT、本人を含む) は肩・手・ポールベクトルからの
    //      簡易2ボーンIKで肘位置を推定する (同設計 Q1 決定)
    // 出力: 上腕 = 静止方向 (0,-1,0) を du (肩->肘) へ向ける体フレーム絶対
    // 回転、前腕 = R_u^-1 ・ R_f の相対回転。
    //
    // v0.6.1 の変更 (本人の実地フィードバック対応):
    // (1) 手・腕が肩や胸に埋まる問題への対策として、手の目標位置と解いた
    //     肘位置を胴体楕円体の外へ押し出してから使う (押し出しは楕円内に
    //     入った点にだけ発動し、通常姿勢は歪めない)。
    // (2) 万歳や手を振る動作で前腕・手が勝手にねじれる問題への対策として、
    //     フレーム (ツイスト) の決め方を変更した。v0.6.0 は swing (最短弧)
    //     を土台に肘平面の法線へ寄せる方式だったが、swing は腕が真上に
    //     近づくとフレームが不定になり (最短弧の特異点)、法線の符号選択も
    //     swing 側の X 軸に依存していたため、速い往復運動でロールが跳んだ。
    //     v0.6.1 では上腕フレームの X 軸を前フレームから平行輸送して連続性
    //     を担保し、法線への寄せは「現在の X 軸に近い側の符号」を目標に
    //     1 更新あたりの角度上限付きで行う (屈曲が小さい領域では寄せの
    //     ゲインを落とすだけで、モード切替はしない)。前腕の絶対回転は
    //     独立に作らず、R_f = Rot(法線, 屈曲角) ・ R_u (ヒンジ回転を
    //     上腕フレームへ合成) とし、前腕のロールが上腕フレームから
    //     機械的に決まるようにした。相対回転は X_u が法線側に揃った
    //     状態では純粋なヒンジ回転 (Euler X ≈ -屈曲角) になる。
    //     ツイストを手の向き (.rot) から決めない方針は v0.5.1/v0.6.0
    //     から不変 (軸対応が未検証のため)。
    //
    // v0.6.2 の変更 (v0.6.1 の実地フィードバック対応):
    // (1) 「一度反転すると戻らない」: v0.6.1 の法線寄せは目標の符号を
    //     現在のフレームに近い側から選んでいたため、平行輸送の蓄積等で
    //     一度反転すると目標自体が反転側に付いて固定された。目標を
    //     foldDir (前腕の折れる側 = IK ではポール側、FBT では実肘側) から
    //     cross(foldDir, du) と一意に決める解剖学アンカーへ変更し、
    //     フレームに自己修正性を持たせた (詳細は solveArmIk 内のコメント)。
    //     初期化も同じアンカーで行う。
    // (2) 「前腕ごと体に埋まる」: v0.6.1 の押し出しは手・肘の「点」と
    //     楕円体だけを見ていたため、点を結ぶ前腕セグメント (太さのある
    //     描画体積) が胴体を横切るケースを防げなかった。描画系の位置で
    //     前腕カプセルと手ボリュームをパック実寸の胴体ボックスと突き
    //     合わせ、めり込みがモデル素の重なり (1px) を超える場合だけ
    //     肘と手ターゲットを脱出方向へ押し出す段を追加した
    //     (correctArmSegments)。楕円体の点押し出しは従来どおり併用する。
    //
    // v0.6.3 の変更 (v0.6.2 の実地フィードバック対応):
    // (1) 「自分で手の角度を変えられない」: IK 経路ではツイストを
    //     コントローラの実回転 (.rot) から決めていなかったため、手首を
    //     ひねってもマネキンの手のロールが変わらなかった。コントローラ
    //     上向きの df 垂直成分と IK フレーム X 軸のなす角をツイスト量と
    //     して前腕へ上乗せする (solveArmIk 末尾)。アンラップ + 上限で
    //     連続化し、回内・回外の往復でも跳ばない。
    // (2) 「肩・胸タッチでまだ貫通する」: ハーネスと実機の乖離の主因は
    //     描画アンカーのモデル誤りだった。プラグインの肩推定は頭に追従
    //     するが、描画ピボットは足元 +1.375m に固定されており、目の
    //     高さ次第で +0.075〜+0.245m、リーン時は水平にもずれる。楕円体・
    //     ボックス・セグメント判定をすべて実アンカー (毎更新、足元と
    //     ジオメトリ実寸から復元) 基準へ変更した。切り分け用の実測手段
    //     として /vivebridge ikdebug (ワンショットキャプチャ) を追加。
    // (3) 「気をつけ姿勢で肘だけ曲げると手が肩にめり込み、さらに曲げる
    //     と反転祭り」: (2) のアンカーずれで肩まわりの判定がずれていた
    //     ことに加え、手が肩に近い領域ではセグメント補正の効きが姿勢の
    //     わずかな変化で入れ替わりやすかった。アンカー修正後のモデルで
    //     屈曲スイープをハーネス検証し、補正の連続性を確認する。
    //
    // v0.6.4 の変更 (v0.6.3 の実地フィードバック + ikdebug 実測対応):
    // (1) 「ツイストが 90 度ずれる・自分の手首の角度が付けられない」:
    //     ikdebug の3キャプチャで、VSE の "<hand>.rot" が両手とも頭の
    //     クォータニオンと小数4桁まで完全一致することを確認した。VSE
    //     ソースでも .rot callable は部位を取らず常に HEAD を返す実装で、
    //     v0.6.3 のツイストは「頭の向き」から計算されていた (90 度ずれの
    //     正体)。部位ごとの実回転は VivePlayer.getBodyPartOrientation を
    //     反射で引く (vseHandOrientation、lefthanded の MAIN/OFF 入替は
    //     VSE 本体のメタデータ規約に合わせる)。駆動方式も VRChat 式へ
    //     変更: ツイスト目標はコントローラ +X 軸 (ナックルライン = 肘
    //     ヒンジ軸) の df 垂直成分とし、IK 前腕フレーム X をそれへ一致
    //     させる。+Y (上面の外向き) の射影は、前腕が前を向いた姿勢で
    //     ヒンジ軸と約 85 度ずれることが実測のキャプチャ1 (右腕前方・
    //     手のひら下向き) からも裏付けられた。軸規約は同キャプチャの
    //     頭クォータニオンで確定: 列 = ローカル軸の像、+X ≈ 体の右、
    //     +Y ≈ 上、-Z = 視線方向 (Bukkit の視線と小数3桁一致)。
    //     グリップの固定角は config hand-twist-offset-degrees で校正可能。
    // (2) 「胸・肩タッチと気をつけ肘曲げでまだ貫通する」: キャプチャ
    //     2/3 の解を再計算すると、前腕カプセルのめり込みは 0.060/0.056m
    //     で、停止条件 (TORSO_FLUSH_PENETRATION = 0.0625 以下) を満たし
    //     て「面一」と判定されていた。しかし描画される前腕は半径
    //     0.125m の円柱ではなく半幅 0.125m の正方形断面 (角の半径
    //     0.177m) で、実フレーム軸から断面の支持量を計算すると実際の
    //     表面めり込みは 0.073/0.092m に達していた。つまり乖離段は
    //     「セグメント補正の停止条件そのもの」: カプセル近似の過小評価
    //     (最大 0.052m) と、一律 0.0625m の flush 許容 (本来は肩側面の
    //     素の重なり 1px 分だけの話) の合算。修正: 胴体ボックスを
    //     前腕フレーム軸方向へ断面支持量 c_i = r (|X_i| + |Z_i|) だけ
    //     膨らませた OBB 判定へ変え、許容量を表面基準でほぼ 0
    //     (SEGMENT_SURFACE_EPS) にした。アンカーや防具マージンは不変。
    // ------------------------------------------------------------------

    /** マネキン (防具立て) のオーナー UUID を逆引きする。見つからなければ null。 */
    private UUID ownerOfStand(ArmorStand stand) {
        for (Map.Entry<UUID, ArmorStand> entry : mannequins.entrySet()) {
            if (entry.getValue() == stand) {
                return entry.getKey();
            }
        }
        return null;
    }

    /** 肩・手 (・肘) のワールド位置から、その腕の IK を解いて状態へ格納する。 */
    private void updateArmIk(Player player, boolean rightArm, Location shoulder, Location hand,
                             Location elbow, Location feet,
                             Vector forward, Vector right) {
        Map<UUID, ArmIkState> map = rightArm ? armIkRight : armIkLeft;
        ArmIkState state = map.computeIfAbsent(player.getUniqueId(), id -> new ArmIkState());
        double sideSign = rightArm ? 1.0 : -1.0;
        double[] h = toBodyLocal(hand.toVector().subtract(shoulder.toVector()), forward, right);
        double[] e = elbow != null
                ? toBodyLocal(elbow.toVector().subtract(shoulder.toVector()), forward, right)
                : null;
        // v0.6.3: 描画アンカー。描画される肩ピボット (足元 + 1.375m、
        // 中心線から ±0.3125m) のワールド位置を復元し、プラグイン肩推定
        // からのずれを体ローカルでソルバーへ渡す
        Vector pivotWorld = feet.toVector()
                .add(new Vector(0, RENDER_PIVOT_HEIGHT, 0))
                .add(right.clone().multiply(sideSign * RENDER_PIVOT_OUT));
        double[] anchorOff = toBodyLocal(pivotWorld.subtract(shoulder.toVector()), forward, right);
        // v0.6.4: コントローラの実回転 (VivePlayer.getBodyPartOrientation
        // の反射取得。メタデータ .rot は頭の回転しか返さないため使わない)
        // を体ローカルな回転行列へ写す。列 = デバイス軸 (ローカル +X/+Y/+Z)
        // の像。軸規約は ikdebug キャプチャ1の頭クォータニオンで確定済み
        // (+X ≈ 体の右、+Y ≈ 上、-Z = 視線/ポインティング方向)。
        double[] ctrlMat = null;
        float[] realRot = vseHandOrientation(player, rightArm);
        if (realRot != null && realRot.length >= 4) {
            double[] rw = quatToMatrix(realRot);
            double[] cx = toBodyLocal(new Vector(rw[0], rw[3], rw[6]), forward, right);
            double[] cy = toBodyLocal(new Vector(rw[1], rw[4], rw[7]), forward, right);
            double[] cz = toBodyLocal(new Vector(rw[2], rw[5], rw[8]), forward, right);
            ctrlMat = new double[]{
                    cx[0], cy[0], cz[0],
                    cx[1], cy[1], cz[1],
                    cx[2], cy[2], cz[2]};
        }
        boolean twistActive = getConfig().getBoolean("hand-twist-from-controller", true);
        double twistOffsetDeg = getConfig().getDouble("hand-twist-offset-degrees", 0.0);
        // チェストプレート装着時は、バニラ防具ジオメトリの膨らみ (約 1px)
        // の分だけ胴体ボックスを大きく見積もる (素肌ボックス基準の flush は
        // 防具表面では約 1px の貫通になるため)。装備はプラグイン自身が
        // ミラーしているので、ここで同じインベントリを見ればよい
        org.bukkit.inventory.ItemStack chestItem = player.getInventory().getChestplate();
        boolean chestWorn = chestItem != null
                && chestItem.getType() != org.bukkit.Material.AIR;
        double torsoGrow = chestWorn
                ? Math.max(0.0, getConfig().getDouble("armor-torso-margin", 0.0625)) : 0.0;
        // v0.6.7: 侵入禁止シェルのマージン。「浮き」の感触はここで
        // 調整する (リビルド不要、/vivebridge reload で反映)
        double shellMargin = Math.max(0.0, getConfig().getDouble(
                "keepout-shell-margin", DEFAULT_KEEPOUT_SHELL_MARGIN));
        solveArmIk(h, e, sideSign, anchorOff, twistActive ? ctrlMat : null,
                twistActive, twistOffsetDeg, torsoGrow, shellMargin, state);
    }

    /** クォータニオン {w, x, y, z} から回転行列 (行優先 3x3) を作る。 */
    private static double[] quatToMatrix(float[] q) {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        double n = Math.sqrt(w * w + x * x + y * y + z * z);
        if (n < 1.0e-9) {
            return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        w /= n;
        x /= n;
        y /= n;
        z /= n;
        return new double[]{
                1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)
        };
    }

    // ------------------------------------------------------------------
    // v0.6.3: ikdebug キャプチャ (ワークストリーム B の実測手段)
    // /vivebridge ikdebug で armed されたプレイヤーの次のポーズ更新時に、
    // 生の VSE 入力 (head/hand の .pos と .rot、足元、bodyYaw) と、解いた
    // 肘・手・送信プロパティ値を1レコードにまとめてログへ出す。ハーネスの
    // モデルと実機の乖離 (描画アンカーの実測、.rot が部位ごとに生きて
    // いるか等) を切り分けるための計測専用機能で、通常運用では発動しない。
    // ------------------------------------------------------------------

    private String buildIkDebugRecord(Player player, ArmorStand stand, Location headLoc,
                                      float[] headRot, Location feet, float bodyYaw,
                                      Location rightHand, Location leftHand,
                                      float[] rightRot, float[] leftRot) {
        StringBuilder sb = new StringBuilder("[ikdebug] ").append(player.getName());
        sb.append(String.format(" bodyYaw=%.2f feet=%s head=%s headYaw=%.2f headPitch=%.2f headRot=%s",
                bodyYaw, fmtLoc(feet), fmtLoc(headLoc), headLoc.getYaw(), headLoc.getPitch(), fmtQuat(headRot)));
        sb.append(String.format(" eyeAboveFeet=%.3f", headLoc.getY() - feet.getY()));
        // v0.6.4: 反射で引いた部位ごとの実回転 (メタデータ .rot との比較用。
        // .rot は頭と一致するはずで、こちらが手の本物の向き)
        sb.append(String.format(" realR=%s realL=%s",
                fmtQuat(vseHandOrientation(player, true)),
                fmtQuat(vseHandOrientation(player, false))));
        org.bukkit.inventory.ItemStack dbgHelmet = player.getInventory().getHelmet();
        org.bukkit.inventory.ItemStack dbgChest = player.getInventory().getChestplate();
        sb.append(String.format(" helmet=%s chest=%s",
                dbgHelmet == null ? "none" : dbgHelmet.getType().name(),
                dbgChest == null ? "none" : dbgChest.getType().name()));
        appendIkDebugArm(sb, "R", armIkRight.get(player.getUniqueId()), rightHand, rightRot);
        appendIkDebugArm(sb, "L", armIkLeft.get(player.getUniqueId()), leftHand, leftRot);
        appendIkDebugLegs(sb, player);
        float[] props = currentPoseDegrees(stand);
        sb.append(" props=[");
        for (int i = 0; i < props.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(POSE_PROPERTY_NAMES[i]).append(String.format("=%.2f", props[i]));
        }
        sb.append("]");
        return sb.toString();
    }

    private void appendIkDebugArm(StringBuilder sb, String tag, ArmIkState st,
                                  Location hand, float[] handRot) {
        if (st == null || hand == null) {
            sb.append(" arm").append(tag).append("=none");
            return;
        }
        sb.append(String.format(" arm%s hand=%s handRot=%s", tag, fmtLoc(hand), fmtQuat(handRot)));
        sb.append(String.format(" h=%s anchor=%s du=%s df=%s elbow=%s handEff=%s flex=%.2f twist=%.2f grow=%.3f gated=%d ctrlX=%s upper=%s fore=%s",
                fmtVec(st.dbgH), fmtVec(st.dbgAnchor), fmtVec(st.dbgDu), fmtVec(st.dbgDf),
                fmtVec(st.dbgElbow), fmtVec(st.dbgHand), st.dbgFlex, st.dbgTwist, st.dbgGrow,
                st.dbgElbowGated ? 1 : 0,
                fmtVec(st.dbgCtrlX),
                fmtDeg(st.upperDeg), fmtDeg(st.foreDeg)));
    }

    /** v0.7.0: ikdebug へ脚モーション層の状態 (検出モード・歩行・脚ごとの解) を追加する。 */
    private void appendIkDebugLegs(StringBuilder sb, Player player) {
        LegMotionState ms = legMotion.get(player.getUniqueId());
        if (ms == null) {
            sb.append(" legs=off");
            return;
        }
        sb.append(String.format(" legMode=%s raw=%d vseMode=%s drop=%.3f gaitPhase=%.2f speedSm=%.2f amp=%.2f",
                trackModeName(ms.mode), ms.rawLevel,
                ms.fbtModeLabel != null ? ms.fbtModeLabel : "?",
                ms.crouchDrop, ms.gait.phase, ms.gait.speedSm, ms.gait.ampSm));
        appendIkDebugLeg(sb, "R", legIkRight.get(player.getUniqueId()));
        appendIkDebugLeg(sb, "L", legIkLeft.get(player.getUniqueId()));
    }

    private void appendIkDebugLeg(StringBuilder sb, String tag, LegIkState st) {
        if (st == null || st.outDu == null) {
            sb.append(" leg").append(tag).append("=none");
            return;
        }
        sb.append(String.format(" leg%s src=%d foot=%s knee=%s du=%s df=%s flex=%.2f gated=%d thigh=%s shin=%s",
                tag, st.dbgSource, fmtVec(st.dbgFoot), fmtVec(st.dbgKnee),
                fmtVec(st.outDu), fmtVec(st.outDf), st.dbgFlex,
                st.dbgKneeGated ? 1 : 0, fmtDeg(st.thighDeg), fmtDeg(st.shinDeg)));
    }

    /** トラッキングモードの表示名 (status / ikdebug 共用)。 */
    private static String trackModeName(int mode) {
        switch (mode) {
            case TRACK_FBT_JOINTS:
                return "FBT関節あり(実データ)";
            case TRACK_FBT_LEGS:
                return "FBT脚のみ(膝はIK推定)";
            default:
                return "3点(脚は手続き生成)";
        }
    }

    private static String fmtLoc(Location l) {
        return l == null ? "null" : String.format("(%.3f,%.3f,%.3f)", l.getX(), l.getY(), l.getZ());
    }

    private static String fmtQuat(float[] q) {
        return q == null || q.length < 4 ? "null"
                : String.format("(%.4f,%.4f,%.4f,%.4f)", q[0], q[1], q[2], q[3]);
    }

    private static String fmtVec(double[] v) {
        return v == null ? "null" : String.format("(%.4f,%.4f,%.4f)", v[0], v[1], v[2]);
    }

    private static String fmtDeg(float[] v) {
        return v == null ? "null" : String.format("(%.2f,%.2f,%.2f)", v[0], v[1], v[2]);
    }

    /** ワールド方向ベクトルを体ローカル座標 (x=右, y=上, z=前) へ変換する。 */
    private static double[] toBodyLocal(Vector w, Vector forward, Vector right) {
        return new double[]{w.dot(right), w.getY(), w.dot(forward)};
    }

    /**
     * 肘IK本体。h は肩原点の手位置 (体ローカル)、elbowReal は実肘位置
     * (あれば。体ローカル)、sideSign は右腕 +1 / 左腕 -1 (ポールの外側成分用)。
     * anchorOff は描画アンカーオフセット (描画ピボット − プラグイン肩推定、
     * 体ローカル)。胴体の楕円体・ボックスと描画セグメントはこのアンカー
     * 基準で評価する。ctrlMat はコントローラの実回転 (体ローカルな行優先
     * 3x3、列 = デバイス軸の像、無ければ null)、twistActive /
     * twistOffsetDeg は手首ツイスト連動の有効化と校正オフセット (度)。
     * shellMargin は v0.6.7 の侵入禁止シェルのマージン (m、config の
     * keepout-shell-margin)。結果は state.upperDeg / state.foreDeg へ
     * 度数で格納される。
     * どんな入力でも NaN や例外を出さない (退化ケースはクランプと既定値で処理)。
     */
    private static void solveArmIk(double[] h, double[] elbowReal, double sideSign,
                                   double[] anchorOff, double[] ctrlMat,
                                   boolean twistActive, double twistOffsetDeg,
                                   double torsoGrow, double shellMargin,
                                   ArmIkState state) {
        // 描画アンカー (v0.6.3)。null の場合は v0.6.2 のモデルと一致する
        // 既定値 (x の 0.0725m 差のみ) を使う
        double[] anchor = anchorOff != null ? anchorOff
                : new double[]{sideSign * (RENDER_PIVOT_OUT - 0.24), 0, 0};
        // 胴体楕円の中心 (描画ピボット基準: 内側 0.3725m・下方 0.24m)
        double[] ellCenter = {
                anchor[0] - sideSign * TORSO_CENTER_IN_FROM_PIVOT,
                anchor[1] - TORSO_CENTER_DOWN,
                anchor[2]};
        // v0.6.1: 手の目標位置を胴体楕円の外へ押し出してから使う (埋没対策)
        // v0.6.3: torsoGrow (防具の膨らみ) は楕円の半径へも加える
        double[] hEff = pushOutOfTorso(h, ellCenter, sideSign, torsoGrow);
        // v0.6.6 (M3): 実肘の妥当性ゲート。VSE の肘メタデータは腕ごとに
        // 有無が flicker するうえ、時々解剖学的にありえない値を返す
        // (実測 REC1 右腕: 手が胴体の前面側にあるのに、肘入力が肩平面
        // の 0.245m 背中側 = 防具込みボックスの背面より後ろ)。そのまま
        // 採用すると腕全体が背中回りで解ける (本人の「手を胸などに
        // 近づけると腕全体が背中に来る」の正体)。手ターゲットが胴体の
        // 前面側 (z >= -HZ) にあるのに肘が背面より後ろにある場合は
        // 実肘を棄却し、ポール IK へフォールバックする。手自体が
        // 背側にある姿勢 (腕を後ろへ回す等) では発動しない。
        // z は肩ローカル = ボックス相対と一致する (ボックス中心の
        // z オフセットはピボット基準で 0 のため)。
        boolean elbowGated = false;
        if (elbowReal != null
                && h[2] >= -TORSO_BOX_HALF_Z
                && elbowReal[2] < -(TORSO_BOX_HALF_Z + torsoGrow)) {
            elbowReal = null;
            elbowGated = true;
        }
        state.dbgElbowGated = elbowGated;
        double[] du; // 上腕方向 (肩 -> 肘)
        double[] df; // 前腕方向 (肘 -> 手)
        double[] elbowPos; // 肘位置 (肩原点、体ローカル)。v0.6.2 のセグメント補正で使う
        if (elbowReal != null && vecLen(elbowReal) > 1.0e-6
                && vecLen(vecSub(h, elbowReal)) > 1.0e-6) {
            // FBT: 実肘データを優先 (同設計の入力仕様)。実肘も楕円内なら押し出す
            double[] e = pushOutOfTorso(elbowReal, ellCenter, sideSign, torsoGrow);
            elbowPos = e;
            du = vecNorm(e);
            double[] rest = vecSub(hEff, e);
            df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
        } else if (vecLen(hEff) < 1.0e-6) {
            // 手が肩とほぼ同位置: 真下に伸ばした姿勢として処理する
            du = new double[]{0, -1, 0};
            df = new double[]{0, -1, 0};
            elbowPos = new double[]{0, -ARM_UPPER_LENGTH, 0};
        } else {
            double d = vecLen(hEff);
            double[] hat = vecScale(hEff, 1.0 / d);
            // 到達距離のクランプ: 伸ばし切りの少し手前で止める (特異点回避)
            double dC = Math.min(d, (ARM_UPPER_LENGTH + ARM_FOREARM_LENGTH) * 0.999);
            dC = Math.max(dC, 0.02);
            // ポールベクトルの hat に垂直な成分 = 肘の逃げ方向
            double[] pole = {sideSign * ELBOW_POLE_OUTWARD, ELBOW_POLE_DOWN, ELBOW_POLE_BACK};
            double[] pHat = perpComponent(pole, hat);
            if (pHat == null) {
                pHat = perpComponent(new double[]{0, 0, -1}, hat);
            }
            if (pHat == null) {
                pHat = perpComponent(new double[]{sideSign, 0, 0}, hat);
            }
            // 肩の角度 (余弦定理): du = hat・cosA + pHat・sinA
            double cosA = clamp(
                    (ARM_UPPER_LENGTH * ARM_UPPER_LENGTH + dC * dC
                            - ARM_FOREARM_LENGTH * ARM_FOREARM_LENGTH)
                            / (2.0 * ARM_UPPER_LENGTH * dC),
                    -1.0, 1.0);
            double sinA = Math.sqrt(Math.max(0.0, 1.0 - cosA * cosA));
            du = vecNorm(vecAdd(vecScale(hat, cosA), vecScale(pHat, sinA)));
            double[] elbow = vecScale(du, ARM_UPPER_LENGTH);
            // v0.6.1: 解いた肘が胴体楕円内なら表面へ押し出し、du / df を組み直す
            double[] elbowPushed = pushOutOfTorso(elbow, ellCenter, sideSign, torsoGrow);
            if (elbowPushed != elbow) {
                elbow = elbowPushed;
                du = vecNorm(elbow);
            }
            elbowPos = elbow;
            double[] rest = vecSub(hEff, elbow);
            // 前腕の向きは (押し出し後の) 実手位置基準 (届かない場合も手の方向を向く)
            df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
        }

        // v0.6.2: 描画セグメント単位の干渉解消。v0.6.1 の点押し出しでは、
        // 肘と手首の「点」が楕円の外にあっても、その間を結ぶ前腕セグメント
        // (実際は太さのある箱) が胴体を横切ってめり込んだ (手を反対側の胸や
        // 肩へ持っていく折り畳み姿勢)。そこで描画される体積そのもの —
        // 前腕カプセル (肘→手首、半径は腕キューブの半幅) と手ボリューム
        // (手首から前腕方向へ伸ばすカプセル) — を、パック実寸の胴体ボックス
        // と突き合わせ、めり込みがモデル素の重なり (1px) を超える場合だけ、
        // 最深点の脱出方向へ肘と手ターゲットを配分して押し出す (肘は上腕長
        // の球面上に保ち、折り畳み角の変化として吸収させる)。干渉しない
        // 姿勢では一切動かさない
        // v0.6.4: 判定基準を厳密モードの有無で切り替える (詳細は
        // correctArmSegments の javadoc)。厳密モードかどうかは、手ターゲットが胴体前面に近接しているかで決める: 胸や肩へ
        // 手を押し当てる姿勢では v0.6.3 のカプセル + flush 0.0625 判定が
        // 実測で表面めり込み 0.073〜0.103m を見逃していた
        // v0.6.5: 近接ポーズ (前面への押し当て + 側面に沿った上昇) は
        // correctCloseSegments へ振り分ける。v0.6.4 の厳密モードは
        // 実測キャプチャ2/3 で手ターゲットを入力から 0.45〜0.56m 移動させ、
        // 肘を肩より上へ持ち上げてしまった (原因: ボックス二次形式の
        // 勾配脱出が上前方を向き、移動予算がパスごとにリセットされ、
        // 前腕長保存が入力セグメント長 (実肘由来で骨長と不一致) を
        // 保存したため、解いたセグメントと描画セグメントがずれていた)。
        // 近接でない姿勢は v0.6.4 と完全に同じ経路 (ビット同一) を通る。
        boolean closeFront = frontProximity(hEff, anchor, sideSign, torsoGrow);
        double flexDeg0 = Math.toDegrees(Math.acos(clamp(vecDot(du, df), -1.0, 1.0)));
        boolean close = closeFront
                || sideProximity(hEff, anchor, sideSign, torsoGrow, flexDeg0)
                || topBackCrossing(hEff, anchor, sideSign, torsoGrow, flexDeg0,
                        du, df, elbowPos, ctrlMat, twistActive, twistOffsetDeg, state);
        boolean backstopM3 = h[2] >= -TORSO_BOX_HALF_Z
                && elbowPos[2] < -(TORSO_BOX_HALF_Z + torsoGrow);
        // v0.6.7 補強 (その2): 手ターゲットが胴体ボックスの前面側
        // 半分のスラブ内 (z が中心面より前で前面より奥) かつボックスの
        // y 範囲内にある押し当ても、プロキシの死角になる (実測:
        // 肘を前に出したまま胸の右端から左へ手を滑らせる開始姿勢。
        // 手は前面の横に外れているため frontProximity に入らず、
        // 前腕が右前角を横切った)。顔の横 (y がボックス上面より上)
        // や前面より手前 (z が前面より前) の手は含まない。
        boolean backstopSlab = h[2] > 0.0
                && h[2] <= TORSO_BOX_HALF_Z + torsoGrow
                && h[1] >= -(TORSO_BOX_DOWN_FROM_PIVOT + TORSO_BOX_HALF_Y + torsoGrow)
                && h[1] <= -TORSO_BOX_DOWN_FROM_PIVOT + TORSO_BOX_HALF_Y + torsoGrow;
        if (!close && (backstopM3 || backstopSlab)) {
            // v0.6.7 補強: 近接プロキシは手ターゲットの位置だけで
            // 判定するため、「手は前面側にあるのに肘が背面より後ろ」
            // という M3 型の姿勢では、描画セグメントが実際にシェルへ
            // 重なっているのに近接扱いにならないケースがあった
            // (実測: 胸の前で手を滑らせる開始姿勢。ポール IK の肘が
            // 背後に解け、前腕が胴体の右前角を横切ってひねり込み
            // SAT 0.10 の重なりを非近接経路が素通りした)。この署名
            // (M3 ゲートと同じ条件) を持つ姿勢に限り、原姿勢の描画
            // セグメント (ひねり込み) がシェルへ重なる場合は近接と
            // して扱う。署名を持たない姿勢 (腕を下ろした姿勢や顔の
            // 横の手など、モデル素の擦れが残る自然な姿勢) は従来と
            // 完全に同じ経路を通る。
            double[] trigCenter = {
                    anchor[0] - sideSign * RENDER_PIVOT_OUT,
                    anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
            double[] trigHalf = {
                    TORSO_BOX_HALF_X + torsoGrow, TORSO_BOX_HALF_Y + torsoGrow,
                    TORSO_BOX_HALF_Z + torsoGrow};
            double rawShellPen = shellPenetrations(elbowPos, hEff, anchor,
                    trigCenter, trigHalf, shellMargin, ctrlMat,
                    twistActive, twistOffsetDeg, state)[0];
            if (rawShellPen > 0.0) {
                close = true;
            }
        }
        if (close) {
            state.closeLatched = true;
        } else if (state.closeLatched) {
            // ラッチ解除は「両セグメントの中心線が素の胴体ボックスから
            // 0.07m 以上離れた」ときだけ。そこでは非近接経路のカプセル
            // 補正も発動しない (発動境界は 0.0625m) ため、経路が
            // 切り替わっても解は連続になる
            double[] cLatch = {
                    anchor[0] - sideSign * RENDER_PIVOT_OUT,
                    anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
            double[] hLatch = {
                    TORSO_BOX_HALF_X + torsoGrow, TORSO_BOX_HALF_Y + torsoGrow,
                    TORSO_BOX_HALF_Z + torsoGrow};
            double[] duL = vecLen(elbowPos) > 1.0e-9 ? vecNorm(elbowPos) : du;
            double[] eL = vecAdd(vecScale(duL, ARM_UPPER_LENGTH), anchor);
            double[] wL = vecAdd(eL, vecScale(df, ARM_FOREARM_LENGTH));
            double[] hEndL = vecAdd(wL, vecScale(df, HAND_SEGMENT_LENGTH));
            double dFore = segmentBoxDeepestClose(eL, wL, cLatch, hLatch, hLatch)[0];
            double dHand = segmentBoxDeepestClose(wL, hEndL, cLatch, hLatch, hLatch)[0];
            if (dFore > 0.07 && dHand > 0.07) {
                state.closeLatched = false;
            } else {
                close = true;
            }
        }
        if (close) {
            // v0.6.5: 近接ポーズでは、肘の「点」自体が胴体ボックスの内側に
            // ある場合は許可面 (前面・側面・上面) から先に押し出しておく。
            // ポール IK の肘は手ターゲットが胸に近いとボックス内部に
            // 解けることがあり (実測キャプチャ2 のポール経路)、内側に
            // 埋まった肘から始まるセグメントは移動予算内では救えない。
            // 実肘も解剖学的に胴体内部には来ないため、内部にある場合は
            // 推定誤差として表面へ戻す。折れる側 (ポール方向) 自体は
            // 変えない。ボックス外の肘には一切触れない
            double[] ePushed = pushOutOfBoxClose(elbowPos, anchor, sideSign, torsoGrow);
            if (ePushed != elbowPos) {
                elbowPos = ePushed;
                du = vecNorm(elbowPos);
                double[] restE = vecSub(hEff, elbowPos);
                df = vecLen(restE) > 1.0e-9 ? vecNorm(restE) : du.clone();
            }
        }
        // v0.6.7: 近接ポーズの解は侵入禁止シェルへのクランプで決める。
        // 原姿勢 (肘は pre-push 済み、手は楕円押し出し済み) に対して、
        // 描画セグメントがシェルへ重なる場合だけ、重なりがなくなる
        // まで姿勢をシェル表面へ射影する。v0.6.5/v0.6.6 の「変位
        // 予算つき最適化 (辞書順ソルバー)」は廃止した: 深い押し当て
        // では予算内で貫通ゼロに届かず、届かない分がそのまま実機の
        // めり込みになっていた (本人の実機報告「全部直ってない」)。
        // クランプには変位予算が無いため、保持ポーズでは必ず表面へ
        // 収束する。射影は重なりの法線成分しか消さないので、表面に
        // 沿った手の動き (滑り) はそのまま通る。
        double[] rawElbow = elbowPos;
        double[] rawHand = hEff;
        double[] bestElbow = null;
        double[] bestHand = null;
        if (close) {
            double[] boxCenter = {
                    anchor[0] - sideSign * RENDER_PIVOT_OUT,
                    anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
            double[] boxHalf = {
                    TORSO_BOX_HALF_X + torsoGrow, TORSO_BOX_HALF_Y + torsoGrow,
                    TORSO_BOX_HALF_Z + torsoGrow};
            double[][] clamped = clampPoseToShell(rawElbow, rawHand, anchor,
                    boxCenter, boxHalf, shellMargin, ctrlMat,
                    twistActive, twistOffsetDeg, state);
            bestElbow = clamped[0];
            bestHand = clamped[1];
            state.dbgShellPen = clamped[2][0];
            state.dbgShellRealPen = clamped[2][1];
        }
        if (close) {
            {
                // v0.6.5: 補正の「適用量」を時間方向にスルー制限する。
                // 近接経路へ入った直後や接触の急変で、解くべき補正が
                // 1 更新で大きく跳ぶと、とくに深い屈曲域ではヒンジ
                // 分解のロール増幅で前腕フレームが数十度跳んで見える
                // (実測: 気をつけ上昇スイープ最上部で 42 度)。適用済み
                // 補正 (原姿勢からの変位ベクトル) を state に保持し、
                // 目標補正への変化を 1 更新あたり CLOSE_CORR_RATE
                // までに制限する。保持ポーズでは数更新で完全な補正に
                // 収束し、静止画の判定には影響しない。補正が不要に
                // なった場合も同じレートで 0 へ戻る (退出も連続)。
                // 非近接経路を通った更新では適用済み補正を破棄する
                double[] tgtE = bestElbow != null
                        ? vecSub(bestElbow, rawElbow) : new double[]{0, 0, 0};
                double[] tgtH = bestElbow != null
                        ? vecSub(bestHand, rawHand) : new double[]{0, 0, 0};
                double[] appE = tgtE;
                double[] appH = tgtH;
                if (state.prevCorrH != null) {
                    double[] dH = vecSub(tgtH, state.prevCorrH);
                    double[] dE = vecSub(tgtE, state.prevCorrE);
                    double dLen = vecLen(dH);
                    double scale = dLen > CLOSE_CORR_RATE
                            ? CLOSE_CORR_RATE / dLen : 1.0;
                    appH = vecAdd(state.prevCorrH, vecScale(dH, scale));
                    appE = vecAdd(state.prevCorrE, vecScale(dE, scale));
                } else if (bestElbow != null) {
                    // 近接経路へ新たに入った場合: 初回から全量を適用せず、
                    // レート分だけ進める (2 更新目以降で収束)
                    double dLen = vecLen(tgtH);
                    if (dLen > CLOSE_CORR_RATE) {
                        double scale = CLOSE_CORR_RATE / dLen;
                        appH = vecScale(tgtH, scale);
                        appE = vecScale(tgtE, scale);
                    }
                }
                state.prevCorrE = appE;
                state.prevCorrH = appH;
                if (vecLen(appH) > 1.0e-9 || vecLen(appE) > 1.0e-9) {
                    elbowPos = vecAdd(rawElbow, appE);
                    hEff = vecAdd(rawHand, appH);
                    du = vecNorm(elbowPos);
                    double[] rest = vecSub(hEff, elbowPos);
                    df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
                }
            }
        } else {
            // 非近接経路を通った更新では、近接補正の適用済み変位を
            // 破棄する (次に近接へ入るときはレート制限つきで入り直す)
            state.prevCorrE = null;
            state.prevCorrH = null;
            // v0.6.4: 補正は2段構えにする。1段目の補正で du/df が変わると
            // フレーム候補 (とくに解剖学アンカー) も変わり、1段目の支持量
            // では最終フレームの断面を過小評価して角部に ~0.02m の表面
            // めり込みが残った (実測)。補正後の du/df で候補を作り直して
            // 2段目を回すことで、確定フレームに近い支持量で仕上げる
            for (int pass = 0; pass < 2; pass++) {
                double[][] exp = frameSupportExpansion(du, df, state);
                double[][] segAdj = correctArmSegments(elbowPos, hEff, anchor, sideSign, torsoGrow,
                        exp[0], exp[1], false);
                if (segAdj[2][0] <= 0.5) {
                    break;
                }
                elbowPos = segAdj[0];
                hEff = segAdj[1];
                du = vecNorm(elbowPos);
                double[] rest = vecSub(hEff, elbowPos);
                df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
            }
            // v0.6.7: ikdebug 用に、非近接解のシェル/実ボックス重なりも
            // クランプと同じ物差しで記録しておく
            {
                double[] boxCenter = {
                        anchor[0] - sideSign * RENDER_PIVOT_OUT,
                        anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
                double[] boxHalf = {
                        TORSO_BOX_HALF_X + torsoGrow, TORSO_BOX_HALF_Y + torsoGrow,
                        TORSO_BOX_HALF_Z + torsoGrow};
                double[] pens = shellPenetrations(elbowPos, hEff, anchor,
                        boxCenter, boxHalf, shellMargin, ctrlMat,
                        twistActive, twistOffsetDeg, state);
                state.dbgShellPen = pens[0];
                state.dbgShellRealPen = pens[1];
            }
        }

        // 肘の屈曲角と肘平面の法線 (最終的な du / df から)
        double flexDeg = Math.toDegrees(Math.acos(clamp(vecDot(du, df), -1.0, 1.0)));
        double[] rawCross = vecCross(du, df);
        boolean crossValid = vecLen(rawCross) > 1.0e-6;
        // 解剖学的クランプ: 屈曲が上限を超えたら、法線まわりの回転で df を再生成する (指摘9)。
        // 回転軸は符号連続性の補正を受けていない現在の肘平面 (rawCross) から取る
        // (軸の符号で再生成先の側が決まるため、現在の形状を正とする)
        if (flexDeg > ELBOW_MAX_FLEX_DEG) {
            double[] axis = crossValid ? perpComponent(vecNorm(rawCross), du) : null;
            if (axis == null) {
                axis = anyPerp(du);
            }
            df = rotateAboutAxis(du, axis, Math.toRadians(ELBOW_MAX_FLEX_DEG));
            flexDeg = ELBOW_MAX_FLEX_DEG;
            rawCross = vecCross(du, df);
            crossValid = vecLen(rawCross) > 1.0e-6;
        }
        double[] normal = crossValid ? vecNorm(rawCross) : null;

        // 平面合わせの重み: デッドゾーン (屈曲小) では寄せのゲインを落とす
        // (指摘9)。v0.6.1 では出力への直接ブレンドではなく、フレーム寄せの
        // 効き具合として使う (モード切替を持たないための変更)
        double w = clamp((flexDeg - ELBOW_PLANE_BLEND_START_DEG)
                / (ELBOW_PLANE_MIN_FLEX_DEG - ELBOW_PLANE_BLEND_START_DEG), 0.0, 1.0);

        // --- フレーム (ツイスト) の決定 (v0.6.1 の平行輸送 + v0.6.2 の解剖学アンカー) ---
        // v0.6.2: 補正目標の符号を「現在のフレームに近い側」から「折り畳み側
        // (= ポール側) で固定」へ変更した。v0.6.1 の方式は、平行輸送の蓄積
        // (ホロノミー) や速い往復運動でフレームが一度反転側へ寄ると、目標
        // 自体が反転側に付いてしまうため、反転したまま固定された (実地報告:
        // 一度アイテムが反転すると戻らない)。目標を foldDir (df の du 垂直
        // 成分 = 前腕が折れる側。IK ではポールベクトルが決める側、FBT では
        // 実肘の側) から cross(foldDir, du) と一意に決めることで、フレームは
        // 自己修正性を持つ: どんな逸脱の後でも、姿勢が戻ればスルーレート
        // 上限の速度で解剖学フレームへ巻き戻る。foldDir が取れない (ほぼ
        // 真っ直ぐ) 場合は -normal が等価なアンカーになる
        double[] x = solveFrameX(du, df, flexDeg, normal, w, state, true);

        // 上腕回転: 列 = [x | -du | x × (-du)] (静止方向 (0,-1,0) が du へ行く)
        double[] negDu = vecScale(du, -1.0);
        double[] zAxis = vecCross(x, negDu);
        double[] rUpper = {
                x[0], negDu[0], zAxis[0],
                x[1], negDu[1], zAxis[1],
                x[2], negDu[2], zAxis[2]
        };
        // 前腕の絶対回転: ヒンジ回転 (法線まわり +屈曲角で du が df へ行く) を
        // 上腕フレームへ合成する。前腕のロールは上腕フレームから決まる
        double[] rFore;
        if (normal == null || flexDeg < 1.0e-9) {
            rFore = rUpper;
        } else {
            rFore = matMultiply(rotationMatrix(normal, Math.toRadians(flexDeg)), rUpper);
        }
        // --- 手首ツイストの連動 (v0.6.4, VRChat 式) ---
        // コントローラの +X 軸 (ナックルライン = 肘ヒンジ軸) の df 垂直
        // 成分へ、IK 前腕フレームの X 軸を一致させる回転量をツイストと
        // し、前腕の絶対回転へ df まわりの回転として上乗せする。ヒンジ
        // 軸がフレーム X に一致する姿勢がツイスト 0 = v0.6.2 の挙動。
        // v0.6.3 の「上向き (+Y) の射影」方式は、前腕が前を向く姿勢では
        // 射影した上向きがヒンジ軸と約 85 度ずれる (実測) ため廃止した。
        // 駆動源もメタデータ .rot (頭の回転しか返さない) から実回転へ
        // 変更済み。適用量はアンラップして連続化し、1 更新あたりの上限
        // で滑らかに追従させる (ベースフレームの解剖学アンカーには触ら
        // ないため、勝手な反転の自己回復は維持される)。ツイストは方向
        // (du / df) を変えないため、位置の解は不変。
        double twistApplied = 0.0;
        if (!twistActive) {
            state.twistDeg = 0.0;
            state.twistInit = false;
        } else {
            double[] rcP = null;
            if (ctrlMat != null) {
                double[] rcX = {ctrlMat[0], ctrlMat[3], ctrlMat[6]};
                double[] proj = vecSub(rcX, vecScale(df, vecDot(rcX, df)));
                if (vecLen(proj) >= TWIST_MIN_UP_PROJ) {
                    rcP = vecNorm(proj);
                }
            }
            if (rcP != null) {
                double[] xf = {rFore[0], rFore[3], rFore[6]};
                double targetDeg = Math.toDegrees(Math.atan2(
                        vecDot(vecCross(xf, rcP), df),
                        clamp(vecDot(xf, rcP), -1.0, 1.0))) - twistOffsetDeg;
                double prev = state.twistInit ? state.twistDeg : 0.0;
                // ±180 のラップをまたいでも連続になるよう、前回値に最も
                // 近い等価角へアンラップしてから上限付きで寄せる
                double unwrapped = targetDeg + 360.0 * Math.round((prev - targetDeg) / 360.0);
                double step = clamp(unwrapped - prev, -TWIST_MAX_STEP_DEG, TWIST_MAX_STEP_DEG);
                state.twistDeg = clamp(prev + step, -TWIST_MAX_DEG, TWIST_MAX_DEG);
                state.twistInit = true;
            } else if (state.twistInit) {
                // ヒンジ軸が取れない (df と平行に近い等) 間はツイストを保持する
                // (0 へ戻すと、境界でアイテムが小刻みに回ってしまうため)
            }
            twistApplied = state.twistInit ? state.twistDeg : 0.0;
            if (Math.abs(twistApplied) > 1.0e-9) {
                rFore = matMultiply(rotationMatrix(df, Math.toRadians(twistApplied)), rFore);
            }
        }

        double[] rRel = matMultiply(matTranspose(rUpper), rFore);
        state.upperDeg = matrixToEulerDegrees(rUpper);
        state.foreDeg = matrixToEulerDegrees(rRel);

        // ikdebug 用の最終解の記録 (体ローカル、肩原点)
        state.dbgH = h.clone();
        state.dbgAnchor = anchor.clone();
        state.dbgDu = du.clone();
        state.dbgDf = df.clone();
        state.dbgElbow = elbowPos.clone();
        state.dbgHand = hEff.clone();
        state.dbgFlex = flexDeg;
        state.dbgGrow = torsoGrow;
        state.dbgTwist = twistApplied;
        state.dbgCtrlX = ctrlMat != null
                ? new double[]{ctrlMat[0], ctrlMat[3], ctrlMat[6]} : null;
    }

    // ------------------------------------------------------------------
    // Stage 3 (S3-2, v0.7.0): 脚の2ボーン IK。
    // 腕 (solveArmIk) と同じ構造で、入力は股関節ピボット原点の
    // 体ローカル座標。legDirs が (du, df) を決め、finishLegPose が
    // 屈曲クランプ + フレーム決定 + Euler 化を行う。クロスフェードは
    // 2つの由来の (du, df) を混ぜてから finishLegPose を1回だけ通す
    // 形で実装する (updateLegMotion 参照)。
    // ------------------------------------------------------------------

    /**
     * 足ターゲット (と実膝があればそれ) から大腿方向 du と脛方向 df を決める。
     * 実膝が妥当性ゲート (過伸展 = 膝が前方へ折れる値、または骨長と
     * 大きく外れる値) に触れた場合は棄却し、ポール IK へフォールバック
     * する (state.dbgKneeGated に記録)。膝はポール (前方) で決めるため、
     * この関数の出力が後方へ折れることはない。
     */
    private static double[][] legDirs(double[] foot, double[] kneeReal, double sideSign,
                                      LegIkState state) {
        boolean gated = false;
        if (kneeReal != null) {
            double dKnee = vecLen(kneeReal);
            double[] rest0 = vecSub(foot, kneeReal);
            if (dKnee < LEG_THIGH_LENGTH * 0.45 || dKnee > LEG_THIGH_LENGTH * 1.6
                    || vecLen(rest0) < 1.0e-6) {
                // 骨長と大きく外れる実膝はノイズとして棄却する
                kneeReal = null;
                gated = true;
            } else {
                // 過伸展ゲート: 屈曲が意味を持つ大きさで、脛の折れ方向が
                // 前方 (+z) なら解剖学的にありえない (膝は後方へしか折れない)
                double[] du0 = vecNorm(kneeReal);
                double[] df0 = vecNorm(rest0);
                double flex0 = Math.toDegrees(Math.acos(clamp(vecDot(du0, df0), -1.0, 1.0)));
                double[] fold0 = perpComponent(df0, du0);
                if (flex0 > LEG_KNEE_GATE_MIN_FLEX_DEG && fold0 != null && fold0[2] > 0.0) {
                    kneeReal = null;
                    gated = true;
                }
            }
        }
        state.dbgKneeGated = gated;
        double[] du;
        double[] df;
        double[] kneePos;
        if (kneeReal != null) {
            // FBT: 実膝データを優先する (腕の FBT 経路と同じ)
            kneePos = kneeReal.clone();
            du = vecNorm(kneePos);
            double[] rest = vecSub(foot, kneePos);
            df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
        } else if (vecLen(foot) < 1.0e-6) {
            du = new double[]{0, -1, 0};
            df = new double[]{0, -1, 0};
            kneePos = new double[]{0, -LEG_THIGH_LENGTH, 0};
        } else {
            double d = vecLen(foot);
            double[] hat = vecScale(foot, 1.0 / d);
            double dC = Math.min(d, (LEG_THIGH_LENGTH + LEG_SHIN_LENGTH) * 0.99995);
            dC = Math.max(dC, 0.02);
            double[] pole = {sideSign * LEG_POLE_OUTWARD, LEG_POLE_DOWN, LEG_POLE_FORWARD};
            double[] pHat = perpComponent(pole, hat);
            if (pHat == null) {
                pHat = perpComponent(new double[]{0, 0, 1}, hat);
            }
            if (pHat == null) {
                pHat = perpComponent(new double[]{sideSign, 0, 0}, hat);
            }
            double cosA = clamp(
                    (LEG_THIGH_LENGTH * LEG_THIGH_LENGTH + dC * dC
                            - LEG_SHIN_LENGTH * LEG_SHIN_LENGTH)
                            / (2.0 * LEG_THIGH_LENGTH * dC),
                    -1.0, 1.0);
            double sinA = Math.sqrt(Math.max(0.0, 1.0 - cosA * cosA));
            du = vecNorm(vecAdd(vecScale(hat, cosA), vecScale(pHat, sinA)));
            kneePos = vecScale(du, LEG_THIGH_LENGTH);
            double[] rest = vecSub(foot, kneePos);
            df = vecLen(rest) > 1.0e-9 ? vecNorm(rest) : du.clone();
        }
        state.dbgFoot = foot.clone();
        state.dbgKnee = kneePos;
        return new double[][]{du, df};
    }

    /**
     * (du, df) から膝屈曲の解剖学的クランプ・フレーム決定・Euler 化を行い、
     * state.thighDeg / state.shinDeg / state.outDu / state.outDf へ格納する。
     * フレーム X のアンカーは腕と符号が逆で、ヒンジ軸 (法線) 自身へ寄せる:
     * 脛は後方へ折れるため法線は +X 側になり、X = 法線 と置くことで
     * まっすぐな脚で R = 恒等 (Euler 0) になり、脛の相対回転が
     * 純ヒンジ (+屈曲, 0, 0) になる (腕は前方屈曲で法線が -X 側に
     * なるため X = -法線 が等価だった)。
     */
    private static void finishLegPose(double[] du, double[] df, LegIkState state) {
        double flexDeg = Math.toDegrees(Math.acos(clamp(vecDot(du, df), -1.0, 1.0)));
        double[] rawCross = vecCross(du, df);
        boolean crossValid = vecLen(rawCross) > 1.0e-6;
        if (flexDeg > LEG_MAX_FLEX_DEG) {
            double[] axis = crossValid ? perpComponent(vecNorm(rawCross), du) : null;
            if (axis == null) {
                axis = anyPerp(du);
            }
            df = rotateAboutAxis(du, axis, Math.toRadians(LEG_MAX_FLEX_DEG));
            flexDeg = LEG_MAX_FLEX_DEG;
            rawCross = vecCross(du, df);
            crossValid = vecLen(rawCross) > 1.0e-6;
        }
        double[] normal = crossValid ? vecNorm(rawCross) : null;
        double w = clamp((flexDeg - LEG_PLANE_BLEND_START_DEG)
                / (LEG_PLANE_MIN_FLEX_DEG - LEG_PLANE_BLEND_START_DEG), 0.0, 1.0);
        double[] x = solveLegFrameX(du, df, flexDeg, normal, w, state, true);
        double[] negDu = vecScale(du, -1.0);
        double[] zAxis = vecCross(x, negDu);
        double[] rThigh = {
                x[0], negDu[0], zAxis[0],
                x[1], negDu[1], zAxis[1],
                x[2], negDu[2], zAxis[2]
        };
        double[] rShin;
        if (normal == null || flexDeg < 1.0e-9) {
            rShin = rThigh;
        } else {
            rShin = matMultiply(rotationMatrix(normal, Math.toRadians(flexDeg)), rThigh);
        }
        double[] rRel = matMultiply(matTranspose(rThigh), rShin);
        state.thighDeg = matrixToEulerDegrees(rThigh);
        state.shinDeg = matrixToEulerDegrees(rRel);
        state.outDu = du.clone();
        state.outDf = df.clone();
        state.dbgFlex = flexDeg;
        state.dbgKnee = vecScale(du, LEG_THIGH_LENGTH);
    }

    /** 脚版のフレーム X 決定 (solveFrameX の符号違い。理由は finishLegPose の javadoc)。 */
    private static double[] solveLegFrameX(double[] du, double[] df, double flexDeg,
                                           double[] normal, double w, LegIkState state,
                                           boolean commit) {
        double[] foldDir = perpComponent(df, du);
        double[] anchorTarget = foldDir != null
                ? vecNorm(vecCross(du, foldDir))
                : (normal != null ? normal.clone() : null);
        double[] x;
        if (state.frameX == null || state.prevDu == null) {
            if (anchorTarget != null) {
                x = anchorTarget;
            } else {
                double[] nInit = normal != null && flexDeg >= LEG_PLANE_MIN_FLEX_DEG
                        ? normal : LEG_DEFAULT_NORMAL;
                double[] rInit = armBoneRotation(du, nInit, w);
                x = new double[]{rInit[0], rInit[3], rInit[6]};
            }
        } else {
            x = transportFrameX(state.prevDu, du, state.frameX);
            double[] xo = perpComponent(x, du);
            x = xo != null ? xo : anyPerp(du);
            if (anchorTarget != null && w > 0.0) {
                double delta = Math.atan2(
                        vecDot(vecCross(x, anchorTarget), du),
                        clamp(vecDot(x, anchorTarget), -1.0, 1.0));
                double step = clamp(delta * FRAME_CORRECTION_GAIN,
                        Math.toRadians(-FRAME_CORRECTION_MAX_STEP_DEG),
                        Math.toRadians(FRAME_CORRECTION_MAX_STEP_DEG));
                if (Math.abs(step) > 1.0e-12) {
                    x = vecNorm(rotateAboutAxis(x, du, step * w));
                    double[] xo2 = perpComponent(x, du);
                    if (xo2 != null) {
                        x = xo2;
                    }
                }
            }
        }
        if (commit) {
            state.frameX = x;
            state.prevDu = du.clone();
        }
        return x;
    }

    /** 脚 IK の単体エントリ (ハーネスと通常経路の共通入口)。 */
    private static void solveLegIk(double[] foot, double[] kneeReal, double sideSign,
                                   LegIkState state) {
        double[][] dirs = legDirs(foot, kneeReal, sideSign, state);
        finishLegPose(dirs[0], dirs[1], state);
    }

    /**
     * v0.6.4: 厳密モード判定。手ターゲットが胴体前面に近接していれば
     * true。座標は肩原点の体ローカル (プラグイン推定系) で受け、
     * 描画アンカーを加えて判定する。肘は数えない: 顔へ手を上げる
     * 姿勢では肘が胸の前に来るのが自然で、肘まで含めるとその姿勢が
     * 厳密側へ倒れて手を押し出してしまう (ハーネスで実証)。
     */
    private static boolean frontProximity(double[] hand, double[] anchor,
                                          double sideSign, double grow) {
        double[] center = {anchor[0] - sideSign * RENDER_PIVOT_OUT,
                anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
        return frontDist(hand, anchor, center, grow) <= FRONT_STRICT_DIST;
    }

    /**
     * 点 (肩原点の体ローカル) の胴体前面までの距離。ボックス内部なら 0、
     * 前面より手前 (z が前面より大きい) なら前面の矩形までの距離、
     * それ以外 (側面・背面・下面でボックスの外) は無限大を返す
     * (側面への近接は腕を下ろした自然な状態そのものなので数えない)。
     * 前面の矩形は x/y を FRONT_STRICT_MARGIN だけ縮めて測る: 腕を
     * まっすぐ前に伸ばすと手や肘は肩のカラム (ボックスの側面の縁の
     * 前方) に来るが、あれは体に押し当てている状態ではない。
     */
    private static double frontDist(double[] p, double[] anchor, double[] center, double grow) {
        double rx = Math.abs(p[0] + anchor[0] - center[0]);
        double ry = Math.abs(p[1] + anchor[1] - center[1]);
        double rz = p[2] + anchor[2] - center[2];
        double hx = TORSO_BOX_HALF_X + grow;
        double hy = TORSO_BOX_HALF_Y + grow;
        double hz = TORSO_BOX_HALF_Z + grow;
        if (rx <= hx && ry <= hy && rz >= -hz && rz <= hz) {
            return 0.0;
        }
        if (rz <= hz) {
            return Double.POSITIVE_INFINITY;
        }
        double dx = Math.max(rx - (hx - FRONT_STRICT_MARGIN), 0.0);
        double dy = Math.max(ry - (hy - FRONT_STRICT_MARGIN), 0.0);
        double dz = rz - hz;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /**
     * v0.6.5: 側面近接の判定。手ターゲットが胴体ボックスの側面・上面・
     * 前面から SIDE_STRICT_DIST 以内にあり、かつ補正前の肘屈曲が
     * SIDE_STRICT_MIN_FLEX_DEG 以上なら true。気をつけ姿勢の腕上げは
     * 手が体の側面に沿って上昇するため、前面矩形だけを見る frontDist
     * では上昇の途中 (手がボックスの側面の縁に沿う区間) が抜ける。
     * 背面 (rz < -hz) や下面 (ry < -hy) からの接近は数えない:
     * 手が体の後ろ側にある姿勢は近接ポーズではない。ボックス内部の
     * 点は距離 0 になるが、それは前面近接側で既に拾われている。
     * 屈曲ゲートは、腕の下ろしや T ポーズ (屈曲ほぼ 0 で手が側面に
     * 近いのが自然) を近接扱いしないため。
     */
    private static boolean sideProximity(double[] hand, double[] anchor,
                                         double sideSign, double grow, double flexDeg) {
        if (flexDeg < SIDE_STRICT_MIN_FLEX_DEG) {
            return false;
        }
        double[] center = {anchor[0] - sideSign * RENDER_PIVOT_OUT,
                anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
        double rx = hand[0] + anchor[0] - center[0];
        double ry = hand[1] + anchor[1] - center[1];
        double rz = hand[2] + anchor[2] - center[2];
        double hx = TORSO_BOX_HALF_X + grow;
        double hy = TORSO_BOX_HALF_Y + grow;
        double hz = TORSO_BOX_HALF_Z + grow;
        if (rz < -hz || ry < -hy) {
            return false;
        }
        double dx = Math.max(Math.abs(rx) - hx, 0.0);
        double dy = Math.max(Math.abs(ry) - hy, 0.0);
        double dz = Math.max(rz - hz, 0.0);
        return Math.sqrt(dx * dx + dy * dy + dz * dz) <= SIDE_STRICT_DIST;
    }

    /**
     * v0.6.6: 「上・背側横切り」近接の判定。実測キャプチャ REC1/REC2
     * の左腕 (注意姿勢の対側の腕) は、手が胴体ボックスの上面より上で
     * 背面より後ろにあり、前腕がボックスの上・背側の角を横切って
     * めり込んでいた (ツイスト込み SAT で +0.062 / +0.077m)。前面
     * 近接でも側面近接でもないため v0.6.5 では無補正だった。
     * 発動条件は4つの積: (1) 屈曲が TOPBACK_MIN_FLEX_DEG 以上
     * (まっすぐな腕の自然な重なりを除外)、(2) 手ターゲットが防具
     * 込みボックスの上面より上、(3) 手ターゲットが素肌ボックスの
     * 背面より後ろ、(4) 描画セグメント (骨座標、ツイスト込み
     * フレーム) が実際にボックスへ接触している。自然姿勢の実測
     * ベースライン (吊り下げ・顔・FBT90・バンザイ等) はいずれも
     * (2)(3) のどちらかを欠くため発動しない。
     */
    private static boolean topBackCrossing(double[] hand, double[] anchor,
                                           double sideSign, double grow, double flexDeg,
                                           double[] du, double[] df, double[] elbowPos,
                                           double[] ctrlMat, boolean twistActive,
                                           double twistOffsetDeg, ArmIkState state) {
        if (flexDeg < TOPBACK_MIN_FLEX_DEG) {
            return false;
        }
        double relY = hand[1] + TORSO_BOX_DOWN_FROM_PIVOT;
        if (relY <= TORSO_BOX_HALF_Y + grow) {
            return false;
        }
        if (hand[2] >= -TORSO_BOX_HALF_Z) {
            return false;
        }
        double[] duB = vecLen(elbowPos) > 1.0e-9 ? vecNorm(elbowPos) : du;
        double[] eB = vecAdd(vecScale(duB, ARM_UPPER_LENGTH), anchor);
        double[] wB = vecAdd(eB, vecScale(df, ARM_FOREARM_LENGTH));
        double[] hEndB = vecAdd(wB, vecScale(df, HAND_SEGMENT_LENGTH));
        double[] center = {anchor[0] - sideSign * RENDER_PIVOT_OUT,
                anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
        double[] half = {TORSO_BOX_HALF_X + grow, TORSO_BOX_HALF_Y + grow,
                TORSO_BOX_HALF_Z + grow};
        double[][] fr = renderFrameAxes(du, df, ctrlMat, twistActive, twistOffsetDeg, state);
        double[][] set = {fr[0], fr[1]};
        double[] sF = worstSatContact(eB, wB, set, center, half, ARM_SEGMENT_RADIUS, null);
        double[] sH = worstSatContact(wB, hEndB, set, center, half, HAND_SEGMENT_RADIUS, null);
        double pen = Math.max(sF != null ? sF[0] : -1.0, sH != null ? sH[0] : -1.0);
        return pen > SEGMENT_SURFACE_EPS;
    }

    /**
     * v0.6.4: OBB 判定用の断面支持量 (胴体ボックスの軸ごとの膨張量) を、
     * 現在の du/df に対するフレーム候補2つ (前フレームの平行輸送 /
     * 解剖学アンカー) の支持量の要素最大で返す。実際に確定するフレーム
     * はこの2つの間へ寄るため、片方だけだと支持量を過小評価して表面
     * めり込みが残る。コントローラ実回転は使わない (ツイスト連動の
     * 有無で位置の解が変わらない性質を保つため)。候補が取れなければ
     * 一様膨張 (カプセル等価) に落とす。
     * 戻り値: {前腕用 expandF, 手用 expandH, 候補Aの xf, 候補Aの zf,
     * 候補Bの xf, 候補Bの zf} (候補が取れなければ null)。
     * v0.6.5: 候補フレームの軸そのものも返す (近接補正の SAT 判定用)。
     * expandF / expandH の計算は v0.6.4 と同一。
     */
    private static double[][] frameSupportExpansion(double[] du, double[] df, ArmIkState state) {
        double[] preXa = null;
        if (state.frameX != null && state.prevDu != null) {
            preXa = perpComponent(transportFrameX(state.prevDu, du, state.frameX), df);
        }
        double[] preXb = null;
        double[] fold0 = perpComponent(df, du);
        if (fold0 != null) {
            preXb = vecNorm(vecCross(fold0, du));
        }
        double[] expandF = new double[3];
        double[] expandH = new double[3];
        boolean anySupport = false;
        double[] axesA = null;
        double[] axesB = null;
        double[] zA = null;
        double[] zB = null;
        int cand = 0;
        for (double[] preX : new double[][]{preXa, preXb}) {
            cand++;
            if (preX == null) {
                continue;
            }
            double[] preXf = perpComponent(preX, df);
            if (preXf == null) {
                continue;
            }
            anySupport = true;
            double[] preZ = vecCross(preXf, vecScale(df, -1.0));
            if (cand == 1) {
                axesA = preXf;
                zA = preZ;
            } else {
                axesB = preXf;
                zB = preZ;
            }
            for (int i = 0; i < 3; i++) {
                double support = Math.abs(preXf[i]) + Math.abs(preZ[i]);
                expandF[i] = Math.max(expandF[i], ARM_SEGMENT_RADIUS * support);
                expandH[i] = Math.max(expandH[i], HAND_SEGMENT_RADIUS * support);
            }
        }
        if (!anySupport) {
            java.util.Arrays.fill(expandF, ARM_SEGMENT_RADIUS);
            java.util.Arrays.fill(expandH, HAND_SEGMENT_RADIUS);
        }
        return new double[][]{expandF, expandH, axesA, zA, axesB, zB};
    }

    /**
     * 点 p (肩原点の体ローカル) が胴体楕円 (中心 center) の内側にあれば、
     * 楕円の表面へ押し出した新しい配列を返す。外側なら p そのまま
     * (同一参照) を返す。押し出しは楕円のスケール空間での放射方向
     * (中心付近の退化時は外側+前方への既定方向を使う)。
     */
    private static double[] pushOutOfTorso(double[] p, double[] center, double sideSign,
                                           double grow) {
        double rx = TORSO_RADIUS_X + grow;
        double ry = TORSO_RADIUS_Y + grow;
        double rz = TORSO_RADIUS_Z + grow;
        double cx = center[0];
        double cy = center[1];
        double cz = center[2];
        double qx = (p[0] - cx) / rx;
        double qy = (p[1] - cy) / ry;
        double qz = (p[2] - cz) / rz;
        double q2 = qx * qx + qy * qy + qz * qz;
        if (q2 >= 1.0) {
            return p;
        }
        double q = Math.sqrt(q2);
        double ux, uy, uz;
        if (q < 1.0e-6) {
            // ほぼ中心: 体の外側かつ前方へ逃がす (スケール空間の単位方向)
            double[] dir = {-sideSign / rx, 0.0, 1.0 / rz};
            double dl = vecLen(dir);
            ux = dir[0] / dl;
            uy = 0.0;
            uz = dir[2] / dl;
        } else {
            ux = qx / q;
            uy = qy / q;
            uz = qz / q;
        }
        return new double[]{
                cx + ux * rx,
                cy + uy * ry,
                cz + uz * rz
        };
    }

    /**
     * v0.6.2: 描画セグメントと胴体ボックスの干渉を解消する。
     * elbow / hand は肩原点の体ローカル座標 (プラグイン推定系)。判定は
     * 描画系 (描画アンカー anchorOff を加えた位置) で行い、胴体ボックスの
     * 中心はアンカー + ピボット相対位置 (中心線方向へ RENDER_PIVOT_OUT、
     * 下方 TORSO_BOX_DOWN_FROM_PIVOT) とする。
     * 戻り値: {補正後の肘, 補正後の手ターゲット, {押し出し回数}}。
     * 押し出し回数 0 の場合は入力と同値 (干渉なし = 一切触っていない)。
     *
     * 手順: 前腕カプセル (肘→手首) と手カプセル (手首→手首+前腕方向×
     * 手の長さ) のうち、より深くめり込んでいる方を対象に、その最深点の
     * 脱出方向 (ボックス最近面の外向き) へ、最深点のパラメータ t で
     * 肘側 (1-t) と手側 t に配分して押し出す。肘は上腕長の球面へ再投影
     * する (骨長を保ったまま折り畳み方だけが変わる)。手を肩や反対側の
     * 胸へ折る姿勢では最深点がセグメント中ほどに来て、肘が体の表面側へ
     * 回り込むことでセグメントが表面に沿うようになる。
     *
     * v0.6.4: 判定基準を「厳密モード」の有無で切り替える (呼び出し側が
     * 手ターゲットの前面近接で決める)。厳密モードでは表面メトリクス
     * (断面支持量で膨らませたボックスに対する深さ <= SEGMENT_SURFACE_EPS)
     * を使い、通常モードでは v0.6.3 と同じカプセルメトリクス
     * (<= TORSO_FLUSH_PENETRATION) を使う。理由: 描画される前腕は
     * 半幅 r の正方形断面プリズムで、カプセル判定は角の分 (最大
     * (√2−1) r ≈ 0.052m) を過小評価するが、自然な姿勢 (腕を体の側面・
     * 背面に沿わせる、顔の前に手を上げる等) ではブロックモデル自体の
     * 角の重なりが実在し (v0.6.2 の出力でも正確な OBB 判定で最大
     * 0.107m)、全面を表面基準 0 にすると自然な姿勢まで押し出して
     * 壊してしまう。逆に、胸に手を押し当てる姿勢では v0.6.3 の
     * カプセル判定が 0.077〜0.103m の表面めり込みを合格にしていた
     * (実測キャプチャ)。「前面に近接 = 体に押し当てている」場合だけ
     * 表面基準で厳密に解くことで、両立させる。
     */
    private static double[][] correctArmSegments(double[] elbowIn, double[] handIn,
                                                 double[] anchorOff, double sideSign,
                                                 double grow,
                                                 double[] expandF, double[] expandH,
                                                 boolean strict) {
        double[] elbow = elbowIn.clone();
        double[] hand = handIn.clone();
        double[] off = anchorOff;
        double[] center = {
                anchorOff[0] - sideSign * RENDER_PIVOT_OUT,
                anchorOff[1] - TORSO_BOX_DOWN_FROM_PIVOT,
                anchorOff[2]};
        double[] halfF = {
                TORSO_BOX_HALF_X + grow + expandF[0],
                TORSO_BOX_HALF_Y + grow + expandF[1],
                TORSO_BOX_HALF_Z + grow + expandF[2]};
        double[] halfH = {
                TORSO_BOX_HALF_X + grow + expandH[0],
                TORSO_BOX_HALF_Y + grow + expandH[1],
                TORSO_BOX_HALF_Z + grow + expandH[2]};
        double[] halfBase = {
                TORSO_BOX_HALF_X + grow, TORSO_BOX_HALF_Y + grow, TORSO_BOX_HALF_Z + grow};
        if (strict) {
            // v0.6.4: 軸ごとの膨張で近似した表面メトリクスは、箱の角を
            // 斜めに回り込む接触で正確な OBB 判定より最大 ~0.04m 浅く
            // 出る (実測キャプチャ2/3 の残差)。厳密モードでは膨張量へ
            // 一律の安全マージンを上乗せして近似差を補償する。
            for (int i = 0; i < 3; i++) {
                halfF[i] += STRICT_EXPAND_INFLATE;
                halfH[i] += STRICT_EXPAND_INFLATE;
            }
        }
        double elbowTravel = 0.0;
        double handTravel = 0.0;
        int pushes = 0;
        // v0.6.4: 厳密モードでは前腕長 (入力の |hand − elbow|) を
        // 補正中ずっと保存する。押し出しが手首を脱出方向へ運ぶだけだと
        // 前腕が伸びてしまい (実測キャプチャ2で 0.375 → 0.513)、
        // 固定長で描画されるボーン列と解がずれる。押し出しのたびに
        // 手を肘中心の球面へ戻し、押し出しを「前腕の回転」として
        // 吸収させる。通常モードは v0.6.3 の挙動を変えないため対象外。
        double segLen0 = vecLen(vecSub(handIn, elbowIn));
        // v0.6.4: 厳密モードでは手の移動予算を絞る。脱出方向への移動を
        // 手が一手に引き受けると、タッチ姿勢で手が胸から浮いてしまう
        // (実測キャプチャ2)。肘 (上腕球面上を回る) に巻き取りを
        // 吸収させ、手はタッチ点の近くに留める。
        double handTravelCap = strict ? STRICT_HAND_TRAVEL_CAP : SEGMENT_PUSH_MAX_TRAVEL;
        for (int iter = 0; iter < SEGMENT_PUSH_MAX_ITERS; iter++) {
            double[] e = vecAdd(elbow, off);
            double[] w = vecAdd(hand, off);
            double[] dfNow = vecSub(hand, elbow);
            dfNow = vecLen(dfNow) > 1.0e-9 ? vecNorm(dfNow) : new double[]{0, -1, 0};
            double[] hend = vecAdd(w, vecScale(dfNow, HAND_SEGMENT_LENGTH));
            double[] cf = segmentContact(e, w, center, halfF, halfBase, ARM_SEGMENT_RADIUS, strict);
            double[] ch = segmentContact(w, hend, center, halfH, halfBase, HAND_SEGMENT_RADIUS, strict);
            if (cf[0] <= 0.0 && ch[0] <= 0.0) {
                break;
            }
            if (cf[0] >= ch[0]) {
                // 前腕セグメントが対象: 最深点の t で肘/手へ配分する
                double[] esc = {cf[1], cf[2], cf[3]};
                double t = cf[4];
                double eStep = SEGMENT_PUSH_STEP * (1.0 - t);
                double hStep = Math.min(SEGMENT_PUSH_STEP * t,
                        Math.max(handTravelCap - handTravel, 0.0));
                if (elbowTravel + eStep > SEGMENT_PUSH_MAX_TRAVEL) {
                    break;
                }
                elbow = vecScale(vecNorm(vecAdd(elbow, vecScale(esc, eStep))), ARM_UPPER_LENGTH);
                hand = vecAdd(hand, vecScale(esc, hStep));
                if (strict) {
                    hand = preserveForearmLength(elbow, hand, segLen0);
                }
                elbowTravel += eStep;
                handTravel += hStep;
            } else {
                // 手ボリュームが対象: 手ターゲットだけを脱出方向へ押す
                double[] esc = {ch[1], ch[2], ch[3]};
                double hStepH = Math.min(SEGMENT_PUSH_STEP,
                        Math.max(handTravelCap - handTravel, 0.0));
                if (hStepH <= 1.0e-9) {
                    break;
                }
                hand = vecAdd(hand, vecScale(esc, hStepH));
                if (strict) {
                    hand = preserveForearmLength(elbow, hand, segLen0);
                }
                handTravel += hStepH;
            }
            pushes++;
        }
        // v0.6.3: 解析的仕上げ。刻み押し出しが反復上限や移動量上限で止まって
        // 残留貫通がある場合、最深点の必要脱出量を丸ごと (上限の残り範囲で)
        // 適用する反復を数回行い、保持ポーズでは確実に基準以下へ収束
        // させる。刻み方式だけだと、実入力の毎ティック変動で「あと少し」が
        // 解けずに残り続け、埋没して見えることがあった
        for (int round = 0; round < 40; round++) {
            double[] e = vecAdd(elbow, off);
            double[] w = vecAdd(hand, off);
            double[] dfNow = vecSub(hand, elbow);
            dfNow = vecLen(dfNow) > 1.0e-9 ? vecNorm(dfNow) : new double[]{0, -1, 0};
            double[] hend = vecAdd(w, vecScale(dfNow, HAND_SEGMENT_LENGTH));
            double[] cf = segmentContact(e, w, center, halfF, halfBase, ARM_SEGMENT_RADIUS, strict);
            double[] ch = segmentContact(w, hend, center, halfH, halfBase, HAND_SEGMENT_RADIUS, strict);
            if (cf[0] <= 0.0 && ch[0] <= 0.0) {
                break;
            }
            if (cf[0] >= ch[0]) {
                double need = cf[0];
                double[] esc = {cf[1], cf[2], cf[3]};
                double t = cf[4];
                double eAmt = Math.min(need * (1.0 - t),
                        SEGMENT_PUSH_MAX_TRAVEL - elbowTravel);
                double hAmt = Math.min(need * t,
                        handTravelCap - handTravel);
                if (eAmt <= 1.0e-9 && hAmt <= 1.0e-9) {
                    break;
                }
                elbow = vecScale(vecNorm(vecAdd(elbow, vecScale(esc, Math.max(eAmt, 0.0)))),
                        ARM_UPPER_LENGTH);
                hand = vecAdd(hand, vecScale(esc, Math.max(hAmt, 0.0)));
                if (strict) {
                    hand = preserveForearmLength(elbow, hand, segLen0);
                }
                elbowTravel += Math.max(eAmt, 0.0);
                handTravel += Math.max(hAmt, 0.0);
            } else {
                double need = ch[0];
                double[] esc = {ch[1], ch[2], ch[3]};
                double hAmt = Math.min(need, handTravelCap - handTravel);
                if (hAmt <= 1.0e-9) {
                    break;
                }
                hand = vecAdd(hand, vecScale(esc, hAmt));
                if (strict) {
                    hand = preserveForearmLength(elbow, hand, segLen0);
                }
                handTravel += hAmt;
            }
            pushes++;
        }
        return new double[][]{elbow, hand, {pushes}};
    }

    /** v0.6.4: 手を肘中心・半径 len の球面へ戻す (前腕長保存)。 */
    private static double[] preserveForearmLength(double[] elbow, double[] hand, double len) {
        double[] d = vecSub(hand, elbow);
        double dl = vecLen(d);
        if (dl <= 1.0e-9 || len <= 1.0e-9) {
            return hand;
        }
        return vecAdd(elbow, vecScale(d, len / dl));
    }

    /**
     * v0.6.5: 点 p (肩原点の体ローカル) が胴体ボックス (防具込みの
     * 素のボックス) の内側にあれば、許可面 (前面 +z・両側面 ±x・
     * 上面 +y) のうち最も近い面から押し出した新しい配列を返す。
     * 外側なら p そのまま (同一参照)。近接ポーズで肘の点自体が
     * ボックス内部に解けている場合の事前処理用 (solveArmIk 参照)。
     * 背面・下面へは決して押し出さない。
     */
    private static double[] pushOutOfBoxClose(double[] p, double[] anchor,
                                              double sideSign, double grow) {
        double[] center = {anchor[0] - sideSign * RENDER_PIVOT_OUT,
                anchor[1] - TORSO_BOX_DOWN_FROM_PIVOT, anchor[2]};
        double hx = TORSO_BOX_HALF_X + grow;
        double hy = TORSO_BOX_HALF_Y + grow;
        double hz = TORSO_BOX_HALF_Z + grow;
        double rx = p[0] + anchor[0] - center[0];
        double ry = p[1] + anchor[1] - center[1];
        double rz = p[2] + anchor[2] - center[2];
        if (Math.abs(rx) > hx || Math.abs(ry) > hy || Math.abs(rz) > hz) {
            return p;
        }
        int ax = 0;
        double sgn = 1.0;
        double best = hx - rx;
        if (hx + rx < best) {
            best = hx + rx;
            sgn = -1.0;
        }
        if (hy - ry < best) {
            best = hy - ry;
            ax = 1;
            sgn = 1.0;
        }
        if (hz - rz < best) {
            ax = 2;
            sgn = 1.0;
        }
        double[] half = {hx, hy, hz};
        double[] out = {p[0] + anchor[0], p[1] + anchor[1], p[2] + anchor[2]};
        out[ax] = center[ax] + sgn * (half[ax] + 0.002);
        return new double[]{out[0] - anchor[0], out[1] - anchor[1], out[2] - anchor[2]};
    }

    /**
     * v0.6.5: 近接ポーズ用の点-ボックス評価。pointBoxSdEsc と同じ
     * {符号付き距離, 脱出方向, 拘束軸} を返すが、脱出方向の選び方が
     * 2 段構えになる:
     * - 点が素のボックス (halfBase) の内側にある場合: 脱出方向を
     *   「許可された面のうち最も近い面の法線」へ吸着させる。許可面は
     *   前面 (+z)・両側面 (±x)・上面 (+y) で、背面 (-z) と下面 (-y)
     *   への脱出は禁止する。理由: v0.6.4 の勾配脱出は、ボックスの
     *   上部前面を横切るセグメントに対して上前方を向き (ボックス
     *   中心がピボットより 0.25m 下にあるため上部では勾配の +y 成分
     *   が大きい)、肘を肩より上へ、手を顔の高さまで引きずり上げた。
     *   実手があるのは前面か側面なのだから、中心線がボックス内部を
     *   通る間は、その面へまっすぐ逃がす。
     * - 点が膨張ボックス (halfExp) の内側だが素のボックスの外側に
     *   ある場合 (プリズムの角がボックスの角に重なるだけの状態):
     *   勾配脱出をそのまま使う。角同士の重なりは斜め方向へ逃がす
     *   のが最短で、面吸着だと遠回りになる。
     * - ボックス外の点は従来どおり最近点から遠ざかる方向。
     */
    private static double[] pointBoxSdEscClose(double[] p, double[] center,
                                               double[] halfExp, double[] halfBase) {
        double[] base = pointBoxSdEsc(p, center, halfExp);
        double rx = p[0] - center[0];
        double ry = p[1] - center[1];
        double rz = p[2] - center[2];
        boolean insideBase = Math.abs(rx) <= halfBase[0]
                && Math.abs(ry) <= halfBase[1] && Math.abs(rz) <= halfBase[2];
        if (!insideBase || base[0] >= 0.0) {
            return base;
        }
        double best = halfExp[0] - rx; // +x 面への脱出距離
        double[] esc = {1.0, 0.0, 0.0};
        double d = halfExp[0] + rx; // -x 面
        if (d < best) {
            best = d;
            esc = new double[]{-1.0, 0.0, 0.0};
        }
        d = halfExp[1] - ry; // 上面 (+y)
        if (d < best) {
            best = d;
            esc = new double[]{0.0, 1.0, 0.0};
        }
        d = halfExp[2] - rz; // 前面 (+z)
        if (d < best) {
            esc = new double[]{0.0, 0.0, 1.0};
        }
        return new double[]{base[0], esc[0], esc[1], esc[2], base[4]};
    }

    /** v0.6.5: segmentBoxDeepest の近接ポーズ版 (2 段構え脱出)。 */
    private static double[] segmentBoxDeepestClose(double[] a, double[] b, double[] center,
                                                   double[] halfExp, double[] halfBase) {
        double[] best = null;
        for (int i = 0; i < SEGMENT_SAMPLES; i++) {
            double t = (double) i / (SEGMENT_SAMPLES - 1);
            double[] p = vecAdd(vecScale(a, 1.0 - t), vecScale(b, t));
            double[] info = pointBoxSdEscClose(p, center, halfExp, halfBase);
            if (best == null || info[0] < best[0]) {
                best = new double[]{info[0], info[1], info[2], info[3], t,
                        info[4], p[0], p[1], p[2]};
            }
        }
        return best;
    }

    /**
     * v0.6.5: セグメントプリズム (a→b、断面は xf/zf 方向に ±radius の
     * 正方形) と胴体ボックス (center, halfBase) の正確な重なりを
     * 分離軸判定 (SAT、15 軸) で評価する。戻り値:
     * {重なり量 (分離していればその軸の隙間の負値), 脱出方向 x/y/z}。
     * 重なりがある場合、脱出方向は最小重なり軸をプリズム中心が
     * ボックス中心から遠ざかる向きへ向けたもの (最小移動ベクトル)。
     * 軸膨張 SDF と違い、角同士の重なりを過大・過小なく測れるため、
     * 近接補正の停止条件はこちらを主に使う (フレーム候補が無い
     * 場合は呼び出し側が SDF 版へフォールバックする)。
     * a / b / center は描画系 (アンカー加算済み) で渡す。
     */
    private static double[] segmentSatContact(double[] a, double[] b, double[] xf, double[] zf,
                                              double[] center, double[] halfBase, double radius,
                                              double[] deepRel) {
        double[] df = vecSub(b, a);
        double len = vecLen(df);
        if (len < 1.0e-9 || xf == null || zf == null) {
            return new double[]{-1.0, 0.0, 0.0, 1.0};
        }
        df = vecScale(df, 1.0 / len);
        double[] mid = vecScale(vecAdd(a, b), 0.5);
        double[][] axes3 = {df, xf, zf};
        double[] ha = {len / 2.0, radius, radius};
        double[] t = vecSub(center, mid);
        double minOv = Double.POSITIVE_INFINITY;
        double[] bestAxis = null;
        double bestTl = 0.0;
        // 判定軸: ボックスの 3 軸 + プリズムの 3 軸 + 交差軸 9 本
        java.util.List<double[]> testAxes = new java.util.ArrayList<>();
        testAxes.add(new double[]{1.0, 0.0, 0.0});
        testAxes.add(new double[]{0.0, 1.0, 0.0});
        testAxes.add(new double[]{0.0, 0.0, 1.0});
        for (double[] ax : axes3) {
            testAxes.add(ax);
        }
        for (double[] ax : axes3) {
            for (int i = 0; i < 3; i++) {
                double[] e = {0.0, 0.0, 0.0};
                e[i] = 1.0;
                double[] cr = vecCross(ax, e);
                if (vecLen(cr) > 1.0e-4) {
                    testAxes.add(vecNorm(cr));
                }
            }
        }
        for (double[] l : testAxes) {
            double ra = 0.0;
            for (int i = 0; i < 3; i++) {
                ra += ha[i] * Math.abs(vecDot(axes3[i], l));
            }
            double rb = halfBase[0] * Math.abs(l[0]) + halfBase[1] * Math.abs(l[1])
                    + halfBase[2] * Math.abs(l[2]);
            double tl = vecDot(t, l);
            double ov = ra + rb - Math.abs(tl);
            if (ov <= 0.0) {
                // この軸で分離している: 接触なし
                return new double[]{ov, 0.0, 0.0, 1.0};
            }
            if (ov < minOv) {
                minOv = ov;
                bestAxis = l;
                bestTl = tl;
            }
        }
        // 脱出方向: プリズム中心がボックス中心から遠ざかる向き。
        // t = center - mid なので、mid を -sign(t·l) 方向へ動かすと
        // その軸の重なりが減る。中心付近で符号が曖昧な場合は最深点の
        // 相対位置で決める
        double sgn = bestTl > 1.0e-9 ? -1.0 : 1.0;
        if (Math.abs(bestTl) <= 1.0e-9 && deepRel != null) {
            sgn = vecDot(bestAxis, deepRel) >= 0.0 ? 1.0 : -1.0;
        }
        double[] esc = vecScale(bestAxis, sgn);
        return new double[]{minOv, esc[0], esc[1], esc[2]};
    }

    /**
     * v0.6.5: フレーム候補 (最大 2 組) のうち最悪の SAT 接触を返す。
     * 候補が 1 つも無ければ null (呼び出し側は SDF 版へフォールバック)。
     * 戻り値: {重なり量, 脱出方向 x/y/z} (segmentSatContact と同じ)。
     */
    private static double[] worstSatContact(double[] a, double[] b, double[][] frameAxes,
                                            double[] center, double[] halfBase, double radius,
                                            double[] deepRel) {
        double[] worst = null;
        for (int i = 0; i + 1 < frameAxes.length; i += 2) {
            double[] xf = frameAxes[i];
            double[] zf = frameAxes[i + 1];
            if (xf == null || zf == null) {
                continue;
            }
            double[] c = segmentSatContact(a, b, xf, zf, center, halfBase, radius, deepRel);
            if (worst == null || c[0] > worst[0]) {
                worst = c;
            }
        }
        return worst;
    }

    /**
     * v0.6.4: セグメント a→b と胴体ボックスの接触を評価し、
     * {基準超過量, 脱出方向 x/y/z, 最深点のパラメータ t} を返す。
     * 超過量 <= 0 なら基準内 (押し出し不要)。
     * strict の場合は表面メトリクス (膨張ボックスに対する深さ、許容
     * SEGMENT_SURFACE_EPS)、そうでなければカプセルメトリクス
     * (素のボックスに対する深さ、許容 TORSO_FLUSH_PENETRATION) を
     * 使う。脱出方向と t は、採用したメトリクスの最深点のもの。
     */
    private static double[] segmentContact(double[] a, double[] b, double[] center,
                                           double[] halfExp, double[] halfBase,
                                           double radius, boolean strict) {
        if (strict) {
            double[] infoS = segmentBoxDeepest(a, b, center, halfExp);
            double excess = -infoS[0] - SEGMENT_SURFACE_EPS;
            return new double[]{excess, infoS[1], infoS[2], infoS[3], infoS[4]};
        }
        double[] infoC = segmentBoxDeepest(a, b, center, halfBase);
        double excess = (radius - infoC[0]) - TORSO_FLUSH_PENETRATION;
        return new double[]{excess, infoC[1], infoC[2], infoC[3], infoC[4]};
    }

    /**
     * 線分 a→b と胴体ボックスの最深点情報 {符号付き距離, 脱出方向 x/y/z,
     * 最深点のパラメータ t, 拘束軸 (内側のときのみ 0/1/2、外側は -1),
     * 最深点の座標 x/y/z} を返す。符号付き距離はボックス外で正、
     * 内側では「最近面までの深さ」の負値。
     */
    private static double[] segmentBoxDeepest(double[] a, double[] b, double[] center,
                                              double[] half) {
        double[] best = null;
        for (int i = 0; i < SEGMENT_SAMPLES; i++) {
            double t = (double) i / (SEGMENT_SAMPLES - 1);
            double[] p = vecAdd(vecScale(a, 1.0 - t), vecScale(b, t));
            double[] info = pointBoxSdEsc(p, center, half);
            if (best == null || info[0] < best[0]) {
                best = new double[]{info[0], info[1], info[2], info[3], t,
                        info[4], p[0], p[1], p[2]};
            }
        }
        return best;
    }

    /**
     * 点 p と胴体ボックスの {符号付き距離, 脱出方向} を返す。外側では
     * 最近点への方向、内側では脱出方向になる。
     * v0.6.3: 内側の脱出方向は「最近面の法線」から「ボックス二次形式の
     * 勾配」へ変更した。最近面方式は、点が面の境界をまたぐたびに脱出
     * 方向が 90 度単位で切り替わり、実入力の微振動と組み合わさると
     * 補正が小刻みに跳ねる (反転祭りの一因)。勾配方向はボックス内部で
     * 連続場になるため、切り替えの跳ねが消える。
     */
    private static double[] pointBoxSdEsc(double[] p, double[] center, double[] half) {
        double[] rel = {p[0] - center[0], p[1] - center[1], p[2] - center[2]};
        double[] d = {
                Math.abs(rel[0]) - half[0],
                Math.abs(rel[1]) - half[1],
                Math.abs(rel[2]) - half[2]};
        double ox = Math.max(d[0], 0.0);
        double oy = Math.max(d[1], 0.0);
        double oz = Math.max(d[2], 0.0);
        double out2 = ox * ox + oy * oy + oz * oz;
        if (out2 > 0.0) {
            double out = Math.sqrt(out2);
            double[] cp = {
                    center[0] + clamp(rel[0], -half[0], half[0]),
                    center[1] + clamp(rel[1], -half[1], half[1]),
                    center[2] + clamp(rel[2], -half[2], half[2])};
            double[] dir = vecSub(p, cp);
            double l = vecLen(dir);
            double[] esc = l > 1.0e-12 ? vecScale(dir, 1.0 / l) : new double[]{1, 0, 0};
            return new double[]{out, esc[0], esc[1], esc[2], -1};
        }
        double[] depth = {
                half[0] - Math.abs(rel[0]),
                half[1] - Math.abs(rel[1]),
                half[2] - Math.abs(rel[2])};
        int ax = 0;
        if (depth[1] < depth[ax]) {
            ax = 1;
        }
        if (depth[2] < depth[ax]) {
            ax = 2;
        }
        // 勾配方向: g = (rel.x/hx^2, rel.y/hy^2, rel.z/hz^2) を正規化。
        // 中心付近で勾配が消える場合は最近面法線へフォールバックする
        double[] g = {
                rel[0] / (half[0] * half[0]),
                rel[1] / (half[1] * half[1]),
                rel[2] / (half[2] * half[2])};
        double gl = vecLen(g);
        double[] esc;
        if (gl > 1.0e-9) {
            esc = vecScale(g, 1.0 / gl);
        } else {
            esc = new double[]{0, 0, 0};
            esc[ax] = rel[ax] >= 0 ? 1.0 : -1.0;
        }
        return new double[]{-depth[ax], esc[0], esc[1], esc[2], ax};
    }

    /**
     * フレームの X 軸の平行輸送: prevD から d への最小回転 (軸 prevD x d) で
     * x を回して返す。prevD と d がほぼ真逆の退化ケースでは任意の垂直軸で
     * 180 度回す (実シーケンスでは 10Hz 更新のため通常は到達しない)。
     */
    private static double[] transportFrameX(double[] prevD, double[] d, double[] x) {
        double dot = clamp(vecDot(prevD, d), -1.0, 1.0);
        if (dot > 0.999999) {
            return x.clone();
        }
        double[] axis = vecCross(prevD, d);
        if (vecLen(axis) < 1.0e-9) {
            return rotateAboutAxis(x, anyPerp(prevD), Math.PI);
        }
        return rotateAboutAxis(x, vecNorm(axis), Math.acos(dot));
    }

    /**
     * 上腕フレームの X 軸を決める (平行輸送 + 解剖学アンカーへの寄せ)。
     * v0.6.5 で solveArmIk 本体から切り出した (計算は同一)。
     * commit = true の場合のみ state.frameX / state.prevDu を更新する。
     * 近接補正が「この du/df で実際に出力されるフレーム」を先読みする
     * ために、commit = false でも呼べるようにしてある。
     */
    private static double[] solveFrameX(double[] du, double[] df, double flexDeg,
                                        double[] normal, double w, ArmIkState state,
                                        boolean commit) {
        double[] foldDir = perpComponent(df, du);
        double[] anchorTarget = foldDir != null
                ? vecNorm(vecCross(foldDir, du))
                : (normal != null ? vecScale(normal, -1.0) : null);
        double[] x;
        if (state.frameX == null || state.prevDu == null) {
            if (anchorTarget != null) {
                // 初期化から解剖学アンカーに置く (swing 由来の初期反転を防ぐ)
                x = anchorTarget;
            } else {
                // 初期化: v0.6.0 と同じ swing + 法線寄せで作った行列の第1列を使う
                double[] nInit = normal != null && flexDeg >= ELBOW_PLANE_MIN_FLEX_DEG
                        ? normal : ELBOW_DEFAULT_NORMAL;
                double[] rInit = armBoneRotation(du, nInit, w);
                x = new double[]{rInit[0], rInit[3], rInit[6]};
            }
        } else {
            // 平行輸送: 前フレームの X 軸を prevDu -> du の最小回転で運ぶ。
            // du が真上付近でも swing のような特異点は生じない
            x = transportFrameX(state.prevDu, du, state.frameX);
            double[] xo = perpComponent(x, du);
            x = xo != null ? xo : anyPerp(du);
            // 肘平面の法線への寄せ: 目標は解剖学アンカー (符号は現在の
            // フレームに依存しない)。1 更新あたりの回転量に上限を設ける
            // ため、反転していても出力は跳ばず、上限速度で巻き戻る
            if (anchorTarget != null && w > 0.0) {
                double[] target = anchorTarget;
                double delta = Math.atan2(
                        vecDot(vecCross(x, target), du),
                        clamp(vecDot(x, target), -1.0, 1.0));
                double step = clamp(delta * FRAME_CORRECTION_GAIN,
                        Math.toRadians(-FRAME_CORRECTION_MAX_STEP_DEG),
                        Math.toRadians(FRAME_CORRECTION_MAX_STEP_DEG));
                if (Math.abs(step) > 1.0e-12) {
                    x = vecNorm(rotateAboutAxis(x, du, step * w));
                    double[] xo2 = perpComponent(x, du);
                    if (xo2 != null) {
                        x = xo2;
                    }
                }
            }
        }
        if (commit) {
            state.frameX = x;
            state.prevDu = du.clone();
        }
        return x;
    }

    /**
     * v0.6.5: 現在の (du, df) と state から、実際に出力される前腕
     * フレームの X/Z 軸 (ツイスト連動なしの場合) を先読みする。
     * solveArmIk のフレーム決定と同じ計算を commit なしで回すため、
     * 近接補正の SAT 判定が「補正後の姿勢で確定するフレーム」に
     * 対して評価できる (候補フレームの射影近似では、補正で df が
     * 大きく回る近接ポーズで実フレームと最大 ~0.1m 分ずれた)。
     * 屈曲クランプ (160 度) は補正ループ側では未適用のため、極端な
     * 折り畳みでは近似になる。
     */
    private static double[][] forearmFrameAxesExact(double[] du, double[] df, ArmIkState state) {
        double flexDeg = Math.toDegrees(Math.acos(clamp(vecDot(du, df), -1.0, 1.0)));
        double[] rawCross = vecCross(du, df);
        double[] normal = vecLen(rawCross) > 1.0e-6 ? vecNorm(rawCross) : null;
        double w = clamp((flexDeg - ELBOW_PLANE_BLEND_START_DEG)
                / (ELBOW_PLANE_MIN_FLEX_DEG - ELBOW_PLANE_BLEND_START_DEG), 0.0, 1.0);
        double[] x = solveFrameX(du, df, flexDeg, normal, w, state, false);
        double[] negDu = vecScale(du, -1.0);
        double[] zAxis = vecCross(x, negDu);
        if (normal == null || flexDeg < 1.0e-9) {
            return new double[][]{x, zAxis};
        }
        double ang = Math.toRadians(flexDeg);
        return new double[][]{
                rotateAboutAxis(x, normal, ang),
                rotateAboutAxis(zAxis, normal, ang)};
    }

    /**
     * v0.6.6 (M2): solveArmIk 末尾のツイスト適用量を、候補の (df,
     * フレーム X 軸) に対して先読みする。v0.6.5 の近接補正はツイスト
     * なしフレームで衝突判定していたため、描画 (ツイスト適用後) と
     * 判定が食い違い、REC2 右腕では「クリア −0.007」が描画では
     * +0.038m の貫通に反転した。計算は末尾の適用ロジックと同一
     * (アンラップと上限の基準は state の前回値)。ツイスト不発なら 0、
     * コントローラ行列が無い/ヒンジ軸が取れない場合は保持中の値を
     * 返す (末尾の挙動と一致)。
     */
    private static double estimateAppliedTwist(double[] df, double[] frameX, double[] ctrlMat,
                                               boolean twistActive, double twistOffsetDeg,
                                               ArmIkState state) {
        if (!twistActive) {
            return 0.0;
        }
        if (ctrlMat == null) {
            return state.twistInit ? state.twistDeg : 0.0;
        }
        double[] rcX = {ctrlMat[0], ctrlMat[3], ctrlMat[6]};
        double[] proj = vecSub(rcX, vecScale(df, vecDot(rcX, df)));
        if (vecLen(proj) < TWIST_MIN_UP_PROJ) {
            return state.twistInit ? state.twistDeg : 0.0;
        }
        double[] rcP = vecNorm(proj);
        double targetDeg = Math.toDegrees(Math.atan2(
                vecDot(vecCross(frameX, rcP), df),
                clamp(vecDot(frameX, rcP), -1.0, 1.0))) - twistOffsetDeg;
        double prev = state.twistInit ? state.twistDeg : 0.0;
        double unwrapped = targetDeg + 360.0 * Math.round((prev - targetDeg) / 360.0);
        double step = clamp(unwrapped - prev, -TWIST_MAX_STEP_DEG, TWIST_MAX_STEP_DEG);
        return clamp(prev + step, -TWIST_MAX_DEG, TWIST_MAX_DEG);
    }

    /**
     * v0.6.6 (M2): 候補 (du, df) が実際に出力時に着る前腕フレーム軸
     * (ツイスト適用済み) を返す。forearmFrameAxesExact の軸を df
     * まわりに推定ツイスト量だけ回したもの。近接補正とその採点は
     * この軸で SAT を評価し、内部メトリクスを描画と一致させる。
     */
    private static double[][] forearmFrameAxesTwisted(double[] du, double[] df, double[] ctrlMat,
                                                      boolean twistActive, double twistOffsetDeg,
                                                      ArmIkState state) {
        double[][] axes = forearmFrameAxesExact(du, df, state);
        double tw = estimateAppliedTwist(df, axes[0], ctrlMat, twistActive, twistOffsetDeg, state);
        if (Math.abs(tw) < 1.0e-9) {
            return axes;
        }
        double ang = Math.toRadians(tw);
        return new double[][]{
                rotateAboutAxis(axes[0], df, ang),
                rotateAboutAxis(axes[1], df, ang)};
    }

    /**
     * v0.6.6: ツイストの「収束値」を先読みする。保持ポーズでは末尾の
     * スルーは数更新で目標角へ収束するため、保持時の描画フレームは
     * estimateAppliedTwist (1 更新分) ではなくこちらになる。近接
     * 補正の採点は保持ポーズの再現が目的 (受け入れ条件も状態的
     * リプレイ ×30) なので、収束フレームで判定する。1 更新分の
     * 推定で判定すると、ツイストが ±175 度のクランプ端へ寄る
     * ポーズで解釈がずれ、到達可能なゼロ貫通 (実測 REC2 右腕で
     * −0.014) を取りこぼす。コントローラ行列が無い/ヒンジ軸が
     * 取れない場合は末尾が保持する値がそのまま収束値。
     */
    private static double estimateConvergedTwist(double[] df, double[] frameX, double[] ctrlMat,
                                                 boolean twistActive, double twistOffsetDeg,
                                                 ArmIkState state) {
        if (!twistActive) {
            return 0.0;
        }
        if (ctrlMat == null) {
            return state.twistInit ? state.twistDeg : 0.0;
        }
        double[] rcX = {ctrlMat[0], ctrlMat[3], ctrlMat[6]};
        double[] proj = vecSub(rcX, vecScale(df, vecDot(rcX, df)));
        if (vecLen(proj) < TWIST_MIN_UP_PROJ) {
            return state.twistInit ? state.twistDeg : 0.0;
        }
        double[] rcP = vecNorm(proj);
        double targetDeg = Math.toDegrees(Math.atan2(
                vecDot(vecCross(frameX, rcP), df),
                clamp(vecDot(frameX, rcP), -1.0, 1.0))) - twistOffsetDeg;
        double prev = state.twistInit ? state.twistDeg : 0.0;
        double unwrapped = targetDeg + 360.0 * Math.round((prev - targetDeg) / 360.0);
        return clamp(unwrapped, -TWIST_MAX_DEG, TWIST_MAX_DEG);
    }

    /**
     * v0.6.6: 候補 (du, df) が保持時に着る前腕フレーム軸
     * (ツイスト収束値で回したもの)。フレーム X は「1 更新分の
     * 先読み」ではなく保持時の収束値を使う: solveFrameX の
     * 解剖学アンカーへの引き寄せは 1 更新あたり上限付きで、
     * 現在の姿勢から遠い候補では 1 更新分の予測と保持時の実
     * フレームが大きくずれる (実測: そのずれのせいで採点上
     * 良く見える姿勢が保持時に 0.35m めり込んだ)。引き寄せの
     * 不動点はアンカーそのもの (foldDir から一意に決まる)
     * なので、屈曲が寄せの効く範囲ではそれを直接使う。寄せが
     * 効かない (ほぼ真っ直ぐ) 場合は平行輸送の先読みに落とす。
     */
    private static double[][] forearmFrameAxesConverged(double[] du, double[] df, double[] ctrlMat,
                                                        boolean twistActive, double twistOffsetDeg,
                                                        ArmIkState state) {
        double flexDeg = Math.toDegrees(Math.acos(clamp(vecDot(du, df), -1.0, 1.0)));
        double[] foldDir = perpComponent(df, du);
        double[][] settled;
        if (foldDir != null && flexDeg > ELBOW_PLANE_BLEND_START_DEG) {
            double[] x = vecNorm(vecCross(foldDir, du));
            double[] negDu = vecScale(du, -1.0);
            double[] zAxis = vecCross(x, negDu);
            double[] rawCross = vecCross(du, df);
            if (vecLen(rawCross) > 1.0e-6 && flexDeg > 1.0e-9) {
                double[] normal = vecNorm(rawCross);
                double ang = Math.toRadians(flexDeg);
                settled = new double[][]{
                        rotateAboutAxis(x, normal, ang),
                        rotateAboutAxis(zAxis, normal, ang)};
            } else {
                settled = new double[][]{x, zAxis};
            }
        } else {
            settled = forearmFrameAxesExact(du, df, state);
        }
        double tw = estimateConvergedTwist(df, settled[0], ctrlMat,
                twistActive, twistOffsetDeg, state);
        if (Math.abs(tw) < 1.0e-9) {
            return settled;
        }
        double ang = Math.toRadians(tw);
        return new double[][]{
                rotateAboutAxis(settled[0], df, ang),
                rotateAboutAxis(settled[1], df, ang)};
    }

    /**
     * v0.6.6: その姿勢が保持時に実際に出力で着るフレームは 1 組だけ
     * (ツイスト無効なら素のフレーム、有効なら収束ツイストで回した
     * フレーム) であり、forearmFrameAxesConverged がそれを再現する。
     * 判定はこの 1 組だけで行う。描画されない素フレームまで
     * 同時に敵に回すと断面が太って見え、変位予算内で解けない
     * 問題になる (実測: REC1 右腕の到達可能下限が 0.087 → 0.011)。
     */
    private static double[][] renderFrameAxes(double[] du, double[] df, double[] ctrlMat,
                                              boolean twistActive, double twistOffsetDeg,
                                              ArmIkState state) {
        return forearmFrameAxesConverged(du, df, ctrlMat, twistActive, twistOffsetDeg, state);
    }

    /**
     * v0.6.7: (肘, 手ターゲット) の姿勢が実際に描画するセグメントと
     * フレーム軸を組み立てる。廃止した scorePoseSat (v0.6.6) と同じ
     * 構成: du は肘方向、df は末尾の解剖学クランプ (屈曲 160 度) を
     * 先読みした前腕方向、フレームは保持時に出力される 1 組
     * (renderFrameAxes、ツイスト込み)。戻り値は描画系 (アンカー
     * 加算済み) の {肘, 手首, 手先, フレームX, フレームZ}。
     */
    private static double[][] poseFrameSegments(double[] elbowPos, double[] handTarget,
                                                double[] anchor, double[] ctrlMat,
                                                boolean twistActive, double twistOffsetDeg,
                                                ArmIkState state) {
        double[] duS = vecLen(elbowPos) > 1.0e-9 ? vecNorm(elbowPos) : new double[]{0, -1, 0};
        double[] elS = vecScale(duS, ARM_UPPER_LENGTH);
        double[] restS = vecSub(handTarget, elbowPos);
        double[] dfS = vecLen(restS) > 1.0e-9 ? vecNorm(restS) : duS;
        double flexS = Math.toDegrees(Math.acos(clamp(vecDot(duS, dfS), -1.0, 1.0)));
        if (flexS > ELBOW_MAX_FLEX_DEG) {
            double[] rcS = vecCross(duS, dfS);
            double[] axisS = vecLen(rcS) > 1.0e-6
                    ? perpComponent(vecNorm(rcS), duS) : null;
            if (axisS == null) {
                axisS = anyPerp(duS);
            }
            dfS = rotateAboutAxis(duS, axisS, Math.toRadians(ELBOW_MAX_FLEX_DEG));
        }
        double[][] fr = renderFrameAxes(duS, dfS, ctrlMat, twistActive, twistOffsetDeg, state);
        double[] eA = vecAdd(elS, anchor);
        double[] wA = vecAdd(vecAdd(elS, vecScale(dfS, ARM_FOREARM_LENGTH)), anchor);
        double[] hEndA = vecAdd(wA, vecScale(dfS, HAND_SEGMENT_LENGTH));
        return new double[][]{eA, wA, hEndA, fr[0], fr[1]};
    }

    /**
     * v0.6.7: 姿勢の描画セグメントとボックス (center, half) の最悪の
     * SAT 接触を返す。戻り値: {重なり量, 脱出方向 x/y/z, 区分
     * (0=前腕 / 1=手), 最深点のパラメータ t (前腕のときのみ意味が
     * ある)}。重なり量 <= 0 なら分離している (値は最も近い軸の
     * 隙間の負値)。脱出方向はプリズム側をボックスから遠ざける
     * 最小移動方向 (MTV)。判定はツイスト込みの描画フレームで行う
     * (v0.6.6 の M2 を継承)。
     */
    private static double[] shellContact(double[] elbowPos, double[] handTarget,
                                         double[] anchor, double[] center, double[] half,
                                         double[] ctrlMat, boolean twistActive,
                                         double twistOffsetDeg, ArmIkState state) {
        double[][] seg = poseFrameSegments(elbowPos, handTarget, anchor,
                ctrlMat, twistActive, twistOffsetDeg, state);
        double[][] set = {seg[3], seg[4]};
        double[] midF = vecScale(vecAdd(seg[0], seg[1]), 0.5);
        double[] midH = vecScale(vecAdd(seg[1], seg[2]), 0.5);
        double[] cF = worstSatContact(seg[0], seg[1], set, center, half,
                ARM_SEGMENT_RADIUS, vecSub(midF, center));
        double[] cH = worstSatContact(seg[1], seg[2], set, center, half,
                HAND_SEGMENT_RADIUS, vecSub(midH, center));
        double penF = cF != null ? cF[0] : -1.0;
        double penH = cH != null ? cH[0] : -1.0;
        if (penF >= penH) {
            // 前腕側が最悪: 最深点のパラメータ t をボックス SDF で取る
            // (押し出しの配分に使う。SAT の重なり量が主基準なのは
            // closeContact 時代と同じ方針)
            double t = 0.5;
            double best = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < SEGMENT_SAMPLES; i++) {
                double tt = (double) i / (SEGMENT_SAMPLES - 1);
                double[] p = vecAdd(vecScale(seg[0], 1.0 - tt), vecScale(seg[1], tt));
                double d = -pointBoxSdEsc(p, center, half)[0];
                if (d > best) {
                    best = d;
                    t = tt;
                }
            }
            return new double[]{penF, cF[1], cF[2], cF[3], 0.0, t};
        }
        return new double[]{penH, cH[1], cH[2], cH[3], 1.0, 0.0};
    }

    /**
     * v0.6.7: 姿勢の (シェル重なり, 実ボックス重なり) を返す。
     * どちらも描画セグメントのツイスト込み SAT で測り、<= 0 なら
     * 侵入なし。シェルは実ボックス (防具込み) を shellMargin だけ
     * 膨らませたもの。
     */
    private static double[] shellPenetrations(double[] elbowPos, double[] handTarget,
                                              double[] anchor, double[] center, double[] half,
                                              double shellMargin, double[] ctrlMat,
                                              boolean twistActive, double twistOffsetDeg,
                                              ArmIkState state) {
        double[] halfShell = {half[0] + shellMargin, half[1] + shellMargin,
                half[2] + shellMargin};
        double penShell = shellContact(elbowPos, handTarget, anchor, center, halfShell,
                ctrlMat, twistActive, twistOffsetDeg, state)[0];
        double penReal = shellContact(elbowPos, handTarget, anchor, center, half,
                ctrlMat, twistActive, twistOffsetDeg, state)[0];
        return new double[]{penShell, penReal};
    }

    /**
     * v0.6.7: 近接ポーズの侵入禁止シェルクランプ。原姿勢 (肘, 手
     * ターゲット) を受け、描画セグメントがシェル (実ボックス +
     * shellMargin) へ重なる間、最小移動ベクトル (SAT の MTV) で
     * 姿勢を表面へ射影し続ける。最適化ではない: 目的関数はなく、
     * 制約は「シェルへ入らない」の 1 つだけ。変位の上限も無い
     * (本人の判断 2026-12-10: 見た目優先。貫通は交渉ではなく
     * 数値上の上限で禁止する)。
     * - 前腕が最悪の間は、最深点のパラメータ t で肘と手へ配分する
     *   (肘は (1-t) 側、手は全量: 手先は肘の移動でも動くため、
     *   最深点の不足を防ぐ)。
     * - 手セグメントが最悪の間は手ターゲットだけを射影する。
     * - 射影は重なりの法線成分しか消さないため、表面に沿った動き
     *   は減衰しない (実手が胸の表面を滑れば描画手も表面を滑る)。
     * 反復は SHELL_CLAMP_MAX_ITERS まで。収束しなければ反復中の
     * 最良姿勢 (シェル重なり最小、同点なら実ボックス重なり最小、
     * 次いで原姿勢からの変位最小) を返すため、原姿勢より悪化する
     * ことはない。戻り値: {肘, 手ターゲット, {シェル重なり, 実重なり}}。
     */
    private static double[][] clampPoseToShell(double[] elbowIn, double[] targetIn,
                                               double[] anchor, double[] center, double[] half,
                                               double shellMargin, double[] ctrlMat,
                                               boolean twistActive, double twistOffsetDeg,
                                               ArmIkState state) {
        double[] halfShell = {half[0] + shellMargin, half[1] + shellMargin,
                half[2] + shellMargin};
        // 姿勢モデルが読むのは肘の「方向」と手の「肘からの方向」だけ
        // なので、射影は球面上の回転として適用する: 肘は上腕長の
        // 球面へ、手は入力セグメント長を保って再射影する。並進の
        // まま動かすと動径成分が無駄に蓄積し、姿勢が変わらないのに
        // 変位だけが膨らむ (初版で実測 1.05m)。
        double segLenIn = vecLen(vecSub(targetIn, elbowIn));
        double[] e = vecLen(elbowIn) > 1.0e-9
                ? vecScale(vecNorm(elbowIn), ARM_UPPER_LENGTH) : elbowIn.clone();
        double[] t = targetIn.clone();
        double[] bestE = e.clone();
        double[] bestT = t.clone();
        double[] bestPens = shellPenetrations(e, t, anchor, center, half, shellMargin,
                ctrlMat, twistActive, twistOffsetDeg, state);
        double bestDisp = 0.0;
        for (int iter = 0; iter < SHELL_CLAMP_MAX_ITERS; iter++) {
            double[] c = shellContact(e, t, anchor, center, halfShell,
                    ctrlMat, twistActive, twistOffsetDeg, state);
            if (c[0] <= 0.0) {
                break;
            }
            double pen = c[0];
            double[] esc = {c[1], c[2], c[3]};
            if (c[4] < 0.5) {
                // 前腕: 肘を (1-t) 側へ回し、手は肘の移動へ追従した
                // うえで t 側の分を担う
                double tt = c[5];
                double[] dE = vecScale(esc, pen * (1.0 - tt));
                double[] eNew = vecAdd(e, dE);
                if (vecLen(eNew) > 1.0e-9) {
                    eNew = vecScale(vecNorm(eNew), ARM_UPPER_LENGTH);
                }
                double[] tNew = vecAdd(vecAdd(t, dE), vecScale(esc, pen * tt));
                double[] rest = vecSub(tNew, eNew);
                if (vecLen(rest) > 1.0e-9 && segLenIn > 1.0e-9) {
                    tNew = vecAdd(eNew, vecScale(vecNorm(rest), segLenIn));
                }
                e = eNew;
                t = tNew;
            } else {
                // 手: 手ターゲットだけを回す (セグメント長は保存)
                double[] tNew = vecAdd(t, vecScale(esc, pen));
                double[] rest = vecSub(tNew, e);
                if (vecLen(rest) > 1.0e-9 && segLenIn > 1.0e-9) {
                    tNew = vecAdd(e, vecScale(vecNorm(rest), segLenIn));
                }
                t = tNew;
            }
            double[] pens = shellPenetrations(e, t, anchor, center, half, shellMargin,
                    ctrlMat, twistActive, twistOffsetDeg, state);
            double disp = vecLen(vecSub(t, targetIn)) + vecLen(vecSub(e, elbowIn));
            // 最良の定義は「違反量」基準: シェルの違反 max(pen, 0) を
            // 最小化し、同点なら実ボックスの違反、次いで隙間
            // (分離している場合は表面へ近い方)、最後に変位。
            // pen そのものを小さい順にすると、分離した姿勢同士で
            // 「表面から最も遠い姿勢」が勝ってしまう
            double vS = Math.max(pens[0], 0.0), bvS = Math.max(bestPens[0], 0.0);
            double vR = Math.max(pens[1], 0.0), bvR = Math.max(bestPens[1], 0.0);
            boolean better = vS < bvS - 1.0e-9
                    || (Math.abs(vS - bvS) <= 1.0e-9
                            && (vR < bvR - 1.0e-9
                                    || (Math.abs(vR - bvR) <= 1.0e-9
                                            && (pens[0] > bestPens[0] + 1.0e-9
                                                    || (Math.abs(pens[0] - bestPens[0]) <= 1.0e-9
                                                            && disp < bestDisp)))));
            if (better) {
                bestPens = pens;
                bestDisp = disp;
                bestE = e.clone();
                bestT = t.clone();
            }
            if (pens[0] <= 0.0) {
                break;
            }
        }
        if (bestPens[0] <= 0.0 && bestDisp > 1.0e-9) {
            // 表面への「着地」: MTV 射影は 1 回の移動で表面を通り
            // 過ぎることがある (フレームが姿勢で回るため)。クリア
            // した姿勢から原姿勢へ向けて補正を二分探索で戻し、
            // シェルを割らない最小の補正 = 表面に接する姿勢を取る。
            // これがクランプの「手が表面に止まる」挙動そのもの。
            double[] rawE = vecLen(elbowIn) > 1.0e-9
                    ? vecScale(vecNorm(elbowIn), ARM_UPPER_LENGTH) : elbowIn.clone();
            double lo = 0.0, hi = 1.0;
            for (int i = 0; i < 12; i++) {
                double mid = 0.5 * (lo + hi);
                double[] eM = vecAdd(rawE, vecScale(vecSub(bestE, rawE), mid));
                if (vecLen(eM) > 1.0e-9) {
                    eM = vecScale(vecNorm(eM), ARM_UPPER_LENGTH);
                }
                double[] tM = vecAdd(targetIn, vecScale(vecSub(bestT, targetIn), mid));
                double[] restM = vecSub(tM, eM);
                if (vecLen(restM) > 1.0e-9 && segLenIn > 1.0e-9) {
                    tM = vecAdd(eM, vecScale(vecNorm(restM), segLenIn));
                }
                double penM = shellContact(eM, tM, anchor, center, halfShell,
                        ctrlMat, twistActive, twistOffsetDeg, state)[0];
                if (penM <= 0.0) {
                    hi = mid;
                } else {
                    lo = mid;
                }
            }
            double[] eF = vecAdd(rawE, vecScale(vecSub(bestE, rawE), hi));
            if (vecLen(eF) > 1.0e-9) {
                eF = vecScale(vecNorm(eF), ARM_UPPER_LENGTH);
            }
            double[] tF = vecAdd(targetIn, vecScale(vecSub(bestT, targetIn), hi));
            double[] restF = vecSub(tF, eF);
            if (vecLen(restF) > 1.0e-9 && segLenIn > 1.0e-9) {
                tF = vecAdd(eF, vecScale(vecNorm(restF), segLenIn));
            }
            double[] pensF = shellPenetrations(eF, tF, anchor, center, half, shellMargin,
                    ctrlMat, twistActive, twistOffsetDeg, state);
            if (pensF[0] <= 0.0) {
                bestE = eF;
                bestT = tF;
                bestPens = pensF;
            }
        }
        if (bestPens[0] <= 0.0) {
            // 表面への吸着 (最近点射影の仕上げ): MTV 射影は到達した
            // 面の場所が経路依存で、押した場所と違う面に着地する
            // ことがある (実測 cap2: 左胸へのタッチが中央前面に
            // 着地)。クリアした姿勢から出発し、「シェルを割らない」
            // 候補だけを採用しながら原姿勢へ引き戻すことで、表面に
            // 沿って押した場所の近くへ滑り着ける。制約 (侵入禁止)
            // は全ステップで硬く保たれるため、これは最適化では
            // なく射影の最近点化である。
            double[][] settled = settleToShellSurface(bestE, bestT, targetIn, segLenIn,
                    anchor, center, halfShell, ctrlMat, twistActive, twistOffsetDeg, state);
            double[] pensS = shellPenetrations(settled[0], settled[1], anchor, center,
                    half, shellMargin, ctrlMat, twistActive, twistOffsetDeg, state);
            if (pensS[0] <= 0.0) {
                bestE = settled[0];
                bestT = settled[1];
                bestPens = pensS;
            }
        }
        return new double[][]{bestE, bestT, bestPens};
    }

    /**
     * v0.6.7: シェルをクリアした姿勢 (肘, 手ターゲット) を、シェル
     * 侵入禁止を保ったまま原ターゲットへ可能な限り引き戻す
     * (パターン探索)。候補は (du, df) の小回転で作り、シェル重なり
     * <= 0 かつ手ターゲットの変位が減る場合だけ採用する。開始姿勢
     * がクリアしていることが前提で、戻り値も常にクリアしている
     * (悪化する手は採用しない)。手ターゲットは肘 + df * segLen の
     * 本物ペアとして保つ。
     */
    private static double[][] settleToShellSurface(double[] elbowIn, double[] targetIn,
                                                   double[] rawTarget, double segLen,
                                                   double[] anchor, double[] center,
                                                   double[] halfShell, double[] ctrlMat,
                                                   boolean twistActive, double twistOffsetDeg,
                                                   ArmIkState state) {
        double[] du = vecLen(elbowIn) > 1.0e-9 ? vecNorm(elbowIn) : new double[]{0, -1, 0};
        double[] e = vecScale(du, ARM_UPPER_LENGTH);
        double[] rest0 = vecSub(targetIn, elbowIn);
        double[] df = vecLen(rest0) > 1.0e-9 ? vecNorm(rest0) : du.clone();
        double[] t = vecAdd(e, vecScale(df, segLen));
        double disp = vecLen(vecSub(t, rawTarget));
        double[][] worldAxes = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        double[] steps = {0.05, 0.025, 0.0125, 0.006};
        for (double step : steps) {
            boolean improved = true;
            int guard = 0;
            while (improved && guard++ < 30) {
                improved = false;
                // df の回転 (手ターゲットは肘中心の球面上を動く)
                for (double[] axv : worldAxes) {
                    for (int sgn = -1; sgn <= 1; sgn += 2) {
                        double[] fn = vecNorm(rotateAboutAxis(df, axv,
                                sgn * step / ARM_FOREARM_LENGTH));
                        double[] tn = vecAdd(e, vecScale(fn, segLen));
                        double dispN = vecLen(vecSub(tn, rawTarget));
                        if (dispN >= disp - 1.0e-6) {
                            continue;
                        }
                        double pen = shellContact(e, tn, anchor, center, halfShell,
                                ctrlMat, twistActive, twistOffsetDeg, state)[0];
                        if (pen <= 0.0) {
                            df = fn;
                            t = tn;
                            disp = dispN;
                            improved = true;
                        }
                    }
                }
                // du の回転 (肘は上腕球面上を動き、手は df を保って追従)
                for (double[] axv : worldAxes) {
                    for (int sgn = -1; sgn <= 1; sgn += 2) {
                        double[] dn = vecNorm(rotateAboutAxis(du, axv,
                                sgn * step / ARM_UPPER_LENGTH));
                        double[] en = vecScale(dn, ARM_UPPER_LENGTH);
                        double[] tn = vecAdd(en, vecScale(df, segLen));
                        double dispN = vecLen(vecSub(tn, rawTarget));
                        if (dispN >= disp - 1.0e-6) {
                            continue;
                        }
                        double pen = shellContact(en, tn, anchor, center, halfShell,
                                ctrlMat, twistActive, twistOffsetDeg, state)[0];
                        if (pen <= 0.0) {
                            du = dn;
                            e = en;
                            t = tn;
                            disp = dispN;
                            improved = true;
                        }
                    }
                }
            }
        }
        return new double[][]{e, t};
    }


    /**
     * 静止方向 (0,-1,0) を d へ向ける骨回転行列 (行優先 3x3)。
     * 基本は v0.5.1 と同じ swing (最短弧) で、twist は肘平面の法線 n の
     * 方向へブレンド率 w で寄せる。w=0 なら従来の swing そのもの。
     */
    private static double[] armBoneRotation(double[] d, double[] normal, double w) {
        double[] swing = swingMatrix(d);
        if (w <= 0.0) {
            return swing;
        }
        // swing フレームのローカル X 軸 (行列の第1列) を、n の d 垂直成分へ回す twist 角。
        // ヒンジ軸は向きを持たないため、符号は swing 側に近い方を選ぶ
        // (逆向きへ合わせると腕が長軸まわりに約180°ロールしてしまう)
        double[] xSwing = {swing[0], swing[3], swing[6]};
        double[] nOrtho = perpComponent(normal, d);
        if (nOrtho == null) {
            return swing;
        }
        if (vecDot(xSwing, nOrtho) < 0) {
            nOrtho = vecScale(nOrtho, -1.0);
        }
        double phi = Math.atan2(vecDot(vecCross(xSwing, nOrtho), d), clamp(vecDot(xSwing, nOrtho), -1.0, 1.0));
        if (Math.abs(phi) < 1.0e-9) {
            return swing;
        }
        return matMultiply(rotationMatrix(d, phi * w), swing);
    }

    /** (0,-1,0) から d への最短弧回転の行列。armSwingDegrees の swing 抽出と同じ式。 */
    private static double[] swingMatrix(double[] d) {
        double qx = -d[2];
        double qy = 0.0;
        double qz = d[0];
        double qw = 1.0 - d[1];
        double norm = Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        if (norm < 1.0e-9) {
            // d が静止方向と真逆 (腕を真上): X 軸まわり 180 度
            return new double[]{1, 0, 0, 0, -1, 0, 0, 0, -1};
        }
        qx /= norm;
        qy /= norm;
        qz /= norm;
        qw /= norm;
        return new double[]{
                1.0 - 2.0 * (qy * qy + qz * qz), 2.0 * (qx * qy - qz * qw), 2.0 * (qx * qz + qy * qw),
                2.0 * (qx * qy + qz * qw), 1.0 - 2.0 * (qx * qx + qz * qz), 2.0 * (qy * qz - qx * qw),
                2.0 * (qx * qz - qy * qw), 2.0 * (qy * qz + qx * qw), 1.0 - 2.0 * (qx * qx + qy * qy)
        };
    }

    /** 単位軸 axis まわり angle (ラジアン) の回転行列 (Rodrigues)。 */
    private static double[] rotationMatrix(double[] axis, double angle) {
        double x = axis[0], y = axis[1], z = axis[2];
        double c = Math.cos(angle), s = Math.sin(angle), t = 1.0 - c;
        return new double[]{
                c + x * x * t, x * y * t - z * s, x * z * t + y * s,
                y * x * t + z * s, c + y * y * t, y * z * t - x * s,
                z * x * t - y * s, z * y * t + x * s, c + z * z * t
        };
    }

    private static double[] rotateAboutAxis(double[] v, double[] axis, double angle) {
        return matVec(rotationMatrix(axis, angle), v);
    }

    /** 行列 (Rz・Ry・Rx 合成) を Euler 角 (度) へ分解する。armSwingDegrees と同じ抽出式。 */
    private static float[] matrixToEulerDegrees(double[] m) {
        double ey = Math.asin(clamp(-m[6], -1.0, 1.0));
        double ex;
        double ez;
        if (Math.abs(Math.cos(ey)) > 1.0e-6) {
            ex = Math.atan2(m[7], m[8]);
            ez = Math.atan2(m[3], m[0]);
        } else {
            ez = 0.0;
            ex = Math.atan2(-m[5], m[4]);
        }
        return new float[]{
                (float) Math.toDegrees(ex),
                (float) Math.toDegrees(ey),
                (float) Math.toDegrees(ez)
        };
    }

    // --- 小物ベクトル/行列演算 (double[3] / 行優先 double[9]) ---

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double[] vecAdd(double[] a, double[] b) {
        return new double[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    private static double[] vecSub(double[] a, double[] b) {
        return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] vecScale(double[] a, double s) {
        return new double[]{a[0] * s, a[1] * s, a[2] * s};
    }

    private static double vecDot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double[] vecCross(double[] a, double[] b) {
        return new double[]{
                a[1] * b[2] - a[2] * b[1],
                a[2] * b[0] - a[0] * b[2],
                a[0] * b[1] - a[1] * b[0]
        };
    }

    private static double vecLen(double[] a) {
        return Math.sqrt(vecDot(a, a));
    }

    /** 正規化。退化入力 (ほぼゼロ) では真下 (0,-1,0) を返し、NaN を出さない。 */
    private static double[] vecNorm(double[] a) {
        double l = vecLen(a);
        if (l < 1.0e-12) {
            return new double[]{0, -1, 0};
        }
        return vecScale(a, 1.0 / l);
    }

    /** v の axis (単位) に垂直な成分を正規化して返す。成分がほぼ無ければ null。 */
    private static double[] perpComponent(double[] v, double[] axis) {
        double[] p = vecSub(v, vecScale(axis, vecDot(v, axis)));
        double l = vecLen(p);
        return l < 1.0e-6 ? null : vecScale(p, 1.0 / l);
    }

    /** d と平行でない軸から作る、d の任意の垂直単位ベクトル。 */
    private static double[] anyPerp(double[] d) {
        double[] a = Math.abs(d[0]) < 0.9 ? new double[]{1, 0, 0} : new double[]{0, 1, 0};
        double[] p = perpComponent(a, d);
        return p != null ? p : new double[]{0, 0, 1};
    }

    private static double[] matMultiply(double[] a, double[] b) {
        double[] r = new double[9];
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                r[row * 3 + col] = a[row * 3] * b[col]
                        + a[row * 3 + 1] * b[3 + col]
                        + a[row * 3 + 2] * b[6 + col];
            }
        }
        return r;
    }

    private static double[] matTranspose(double[] a) {
        return new double[]{a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8]};
    }

    private static double[] matVec(double[] m, double[] v) {
        return new double[]{
                m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
                m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
        };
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
            case "ikdebug": {
                // v0.6.3: 次のポーズ更新で生入力と解をキャプチャする
                // (コマンド自体がゲート: vivebridge.admin = OP のみ)。
                // 対象は送信者自身 (プレイヤーの場合) か、最初の VR プレイヤー
                Player target = sender instanceof Player ? (Player) sender : null;
                if (target == null || !isVrPlayer(target)) {
                    target = null;
                    for (Player p : Bukkit.getOnlinePlayers()) {
                        if (isVrPlayer(p)) {
                            target = p;
                            break;
                        }
                    }
                }
                if (target == null) {
                    sender.sendMessage("[ViveBridge] ikdebug: VR プレイヤーがいません。");
                    return true;
                }
                String last = ikDebugLast.get(target.getUniqueId());
                if (last != null) {
                    for (String line : last.split("\n")) {
                        sender.sendMessage(line);
                    }
                }
                ikDebugArmed.add(target.getUniqueId());
                sender.sendMessage("[ViveBridge] ikdebug: " + target.getName()
                        + " の次のポーズ更新をキャプチャします。姿勢を保ってもう一度実行すると表示します (ログにも残ります)。");
                return true;
            }
            case "status":
            default:
                int vrCount = 0;
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (isVrPlayer(p)) {
                        vrCount++;
                        String legInfo = "";
                        LegMotionState lms = legMotion.get(p.getUniqueId());
                        if (lms != null) {
                            legInfo = " / 脚トラッキング: " + trackModeName(lms.mode)
                                    + (lms.fbtModeLabel != null
                                            ? " (VSE: " + lms.fbtModeLabel + ")" : "");
                        }
                        sender.sendMessage("[ViveBridge] VR: " + p.getName()
                            + " / マネキン: " + (mannequins.containsKey(p.getUniqueId()) ? "あり" : "なし")
                            + legInfo);
                    }
                }
                sender.sendMessage("[ViveBridge] VRプレイヤー " + vrCount + " 人 / マネキン " + mannequins.size() + " 体"
                    + " / デモモード: " + (getConfig().getBoolean("demo-mode", false) ? "ON" : "OFF")
                    + " / Java向けマネキン表示: " + (getConfig().getBoolean("show-mannequin-to-java", false) ? "ON" : "OFF")
                    + " / ヘッドフォールバック: " + (getConfig().getBoolean("mannequin-player-head-fallback", false) ? "ON" : "OFF")
                    + " / 非VR時マネキン非表示: " + (getConfig().getBoolean("mannequin-hide-when-not-vr", true)
                        ? "ON (" + Math.max(0, getConfig().getInt("mannequin-hide-delay-ticks", 60)) + " tick)" : "OFF")
                    + " / 手首ツイスト連動: " + (getConfig().getBoolean("hand-twist-from-controller", true) ? "ON" : "OFF")
                    + " / 脚モーション層: " + (getConfig().getBoolean("leg-motion-layer", true) ? "ON" : "OFF"));
                return true;
        }
    }
}
