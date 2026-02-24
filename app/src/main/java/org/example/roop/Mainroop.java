package org.example.roop;

import com.comsol.model.Model;
import org.example.study.Study;

public class Mainroop {
    private final Model model;
    private final Study studyManager;
    private final int maxIterations;

    private final double gvMax     = 0.4;
    private final double lagGvUp   = 0.05;  // 固定メッシュでは保守的に (FreeFEM=0.5 は適応メッシュ前提)
    private final double lagGvDown = 0.05;
    private final int    gvLoop    = 30;    // FreeFEM: GvLoop (volume ramp steps)
    private final double volInit   = 1.0;   // initial volume fraction (all material)

    private double lagGv          = 0.0;   // overridden in optimize() from actual sensitivity
    private double currentGvMaxEx = 1.0;   // volume target (ramped each iter)

    // ひずみ部分のみ (chiP 依存なし) → withsol('sol1', ...) 内で安全に使用できるのだ
    private static final String TD1_STRAIN_ONLY =
        "(comp1.A1_v*(solid.eXX+solid.eYY)^2 + 2*comp1.A2_v*(solid.eXX^2+solid.eYY^2+2*solid.eXY^2))*root.E0";

    public Mainroop(Model model, Study studyManager, int maxIterations) {
        this.model = model;
        this.studyManager = studyManager;
        this.maxIterations = maxIterations;
    }

    public void optimize() {
        System.out.println("=== Starting Topology Optimization ===");

        // 【修正2】 LagGv 初期値 = 1.0 (正規化済み感度スケールに合わせる)
        // FreeFEM は E=1 で AbsTd1≈0.01 なので LagGv_init = AbsTd1 でも機能するが、
        // COMSOL は E=1e11 で AbsTd1≈2 となり初手で phi が -1 に落ちてしまう。
        // sensitivity は既に /AbsTd1 で正規化されているので LagGv_init = 1.0 が正しい。
        studyManager.runSolid();  // AbsTd1 計算のために先行実行するのだ
        lagGv = 1.0;
        model.param().set("LagGv", String.valueOf(lagGv));
        System.out.println("Initial LagGv = " + lagGv);

        long startTime = System.currentTimeMillis();

        try {
            for (int iter = 1; iter <= maxIterations; iter++) {
                System.out.println("\n--- Iteration " + iter + " ---");

                // 【修正4】 体積制約目標を volInit=1.0 から gvMax=0.4 へ gvLoop=30回で線形ランプ
                // (FreeFEM: ComptObjConst.edp GvMaxEx)
                currentGvMaxEx = (iter <= gvLoop) ?
                    volInit - ((volInit - gvMax) / gvLoop) * (iter - 1) :
                    gvMax;

                String solCurrent = (iter % 2 == 1) ? "sol2" : "sol3";
                String solPrev    = (iter % 2 == 1) ? "sol3" : "sol2";

                // --- 1. 弾性解析 ---
                // iter=1 は optimize() の先頭で実行済みなのでスキップするのだ
                if (iter > 1) {
                    studyManager.runSolid();
                }

                // --- 2. phi_old: 前ステップの結果を [-1, +1] にクリップして設定 ---
                // iter=1: Variableparam の初期値 "1.0" をそのまま使うのだ
                if (iter > 1) {
                    model.component("comp1").variable("var1")
                        .set("phi_old", "min(1.0, max(-1.0, withsol('" + solPrev + "', u2)))");
                }

                // --- 3. AbsTd1: 感度絶対値の平均 (dset1/sol1 上で計算) ---
                // FreeFEM: AbsTd1 = int2d(Sh)(abs(Td1(u,chiP)))/volFDD
                double absTd1 = computeScalar("intop1(abs(comp1.TD1_local))/intop1(1.0)", "dset1");
                if (absTd1 == 0.0) absTd1 = 1.0;
                model.component("comp1").variable("var1")
                    .set("AbsTd1", String.valueOf(absTd1));

                // --- 4. ソース項設定 (FreeFEM 準拠: CdF * (sens/AbsTd1 - LagGv)) ---
                // ※ 10.0 の余分な係数を削除してFreeFEMと一致させるのだ
                // phiPrevStr をイタレーション毎に変えることで強制再コンパイルするのだ
                String phiPrevStr = (iter == 1) ? "1.0"
                    : "min(1.0, max(-1.0, withsol('" + solPrev + "', u2)))";
                String sensitivityExpr = "withsol('sol1', " + TD1_STRAIN_ONLY + ") * comp1.chiP";
                String sourceFormula = "(" + phiPrevStr + "/root.dt) + root.CdF * "
                    + "(" + sensitivityExpr + " / comp1.AbsTd1 - root.LagGv)";
                model.component("comp1").physics("c").feature("cfeq1").set("f", sourceFormula);

                // --- 5. レベルセット解析 ---
                model.sol(solCurrent).runAll();

                // --- 6. ls_dset を最新結果に向ける ---
                model.result().dataset("ls_dset").set("solution", solCurrent);

                // --- 7. 【修正1・最重要】 phi_old = clip(u2, -1, +1) ---
                // FreeFEM: ophi = phi*(phi<=1.0)*(phi>=-1.0)+1.*(phi>1.0)-1.*(phi<-1.0)
                // これがないと phi が ±∞ に発散するのだ
                model.component("comp1").variable("var1")
                    .set("phi_old", "min(1.0, max(-1.0, withsol('" + solCurrent + "', u2)))");

                // --- 8. 進捗表示 ---
                double phiAvg = computeScalar("intop1(u2)/intop1(1.0)", "ls_dset");
                long elapsed = System.currentTimeMillis() - startTime;
                double avgPerIterMs = (double) elapsed / iter;
                long remainingMs = (long)(avgPerIterMs * (maxIterations - iter));
                System.out.println(String.format(
                    "[Iter %d/%d] u2_avg=%.4f | GvTarget=%.3f | Elapsed: %s | Avg: %.1fs | Remaining: %s",
                    iter, maxIterations, phiAvg, currentGvMaxEx,
                    formatDuration(elapsed / 1000),
                    avgPerIterMs / 1000.0,
                    formatDuration(remainingMs / 1000)));

                // --- 9. ラグランジュ乗数更新 (FreeFEM 相対比例更新) ---
                updateLagrangeMultiplier();
                System.out.println("LagGv: " + String.format("%.6f", lagGv));

                // --- 10. 定期保存 ---
                if (iter % 20 == 0) {
                    model.save("Topology_Result_Step_" + iter + "_new.mph");
                }
            }
        } catch (Exception e) {
            System.out.println("Error: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void updateLagrangeMultiplier() {
        // FreeFEM: ComptLagNorm.edp
        // GvEx = vol/volFDD - GvMaxEx
        // LagGvD = ±LagGvUp/Down * abs(GvEx / GvMaxEx)
        double currentVol = computeScalar("intop1(comp1.chiV)/intop1(1.0)", "ls_dset");
        double GvEx = currentVol - currentGvMaxEx;
        double lagGvD = (GvEx >= 0.0) ?
              lagGvUp   * Math.abs(GvEx / currentGvMaxEx) :
            - lagGvDown * Math.abs(GvEx / currentGvMaxEx);
        lagGv += lagGvD;
        model.param().set("LagGv", String.valueOf(lagGv));
    }

    private static String formatDuration(long seconds) {
        if (seconds < 60) return seconds + "s";
        long mins = seconds / 60;
        long secs = seconds % 60;
        if (mins < 60) return String.format("%dm%02ds", mins, secs);
        return String.format("%dh%02dm%02ds", mins / 60, mins % 60, secs);
    }

    private double computeScalar(String expr, String dset) {
        if (model.result().numerical().index("temp_eval") >= 0) {
            model.result().numerical().remove("temp_eval");
        }
        var eval = model.result().numerical().create("temp_eval", "EvalGlobal");
        eval.set("expr", expr);
        eval.set("data", dset);
        double[][] results = eval.getReal();
        model.result().numerical().remove("temp_eval");
        return (results != null && results.length > 0 && results[0].length > 0) ? results[0][0] : 0.0;
    }
}
