package org.example.study;

import com.comsol.model.Model;

/**
 * 構造解析(std1)とレベルセット更新(std2)のスタディ設定を管理するクラスなのだ。
 */
public class Study {

    private final Model model;

    private static final String STD_SOLID = "std1";
    private static final String SOL_SOLID = "sol1";
    private static final String STD_LS = "std2";
    private static final String SOL_LS   = "sol2"; // レベルセット バッファA
    private static final String SOL_LS_B = "sol3"; // レベルセット バッファB (ダブルバッファ用)

    public Study(Model model) {
        this.model = model;
    }

    public void setup() {
        createSolidStudy();
        createLevelsetStudy();   // sol2 (バッファA)
        createLevelsetSolverB(); // sol3 (バッファB)
    }

    // Study.java の createSolidStudy メソッド内
    private void createSolidStudy() {
        if (model.study().index(STD_SOLID) < 0) {
            model.study().create(STD_SOLID).create("stat", "Stationary")
                    .set("activate", new String[] { "solid", "on", "c", "off" });
        }

        if (model.sol().index(SOL_SOLID) < 0) {
            model.sol().create(SOL_SOLID).study(STD_SOLID);
            // ★自動生成を呼ぶことで dset1 というデータセットが作られるのだ
            model.sol(SOL_SOLID).createAutoSequence(STD_SOLID);
        }
    }

    private void createLevelsetStudy() {
        if (model.study().index(STD_LS) < 0) {
            var std = model.study().create(STD_LS);
            var stat = std.create("stat", "Stationary");
            stat.set("activate", new String[] { "solid", "off", "c", "on" });
            // initmethod/initsol を設定すると createAutoSequence が sol1 (ソリッド解) を
            // 変数参照として使い、phi を含まないソルバーを生成してしまうため除外するのだ
        }

        if (model.sol().index(SOL_LS) < 0) {
            var sol = model.sol().create(SOL_LS);
            sol.study(STD_LS);

            // createAutoSequence は active physics の検出に問題があるため
            // 手動でソルバーフィーチャーを作成するのだ
            sol.create("st1", "StudyStep");
            sol.feature("st1").set("study", STD_LS);
            sol.feature("st1").set("studystep", "stat");
            sol.feature("st1").label("方程式をコンパイル: レベルセット");

            sol.create("v1", "Variables");
            sol.feature("v1").set("control", "stat");
            sol.feature("v1").label("従属変数: レベルセット");

            sol.create("s1", "Stationary");
            sol.feature("s1").set("control", "stat");
            sol.feature("s1").label("定常ソルバー: レベルセット");

            // sol2 を参照する明示的データセットを作成するのだ
            // COMSOLの手動ソルバーでは createAutoSequence と異なりデータセットが自動生成されない
            if (model.result().dataset().index("ls_dset") < 0) {
                model.result().dataset().create("ls_dset", "Solution");
                model.result().dataset("ls_dset").set("solution", SOL_LS);
            }
        }
    }

    /**
     * sol3 (バッファB) を作成するのだ。sol2 と同じ std2 を参照する別ソルバー列なのだ。
     * ダブルバッファ方式: 「今解くバッファ」と「前ステップ参照バッファ」を分けることで
     * withsol が自身の実行中ストレージを参照する循環参照エラーを回避するのだ。
     */
    private void createLevelsetSolverB() {
        if (model.sol().index(SOL_LS_B) < 0) {
            var sol = model.sol().create(SOL_LS_B);
            sol.study(STD_LS);

            sol.create("st1", "StudyStep");
            sol.feature("st1").set("study", STD_LS);
            sol.feature("st1").set("studystep", "stat");
            sol.feature("st1").label("方程式をコンパイル: レベルセットB");

            sol.create("v1", "Variables");
            sol.feature("v1").set("control", "stat");
            sol.feature("v1").label("従属変数: レベルセットB");

            sol.create("s1", "Stationary");
            sol.feature("s1").set("control", "stat");
            sol.feature("s1").label("定常ソルバー: レベルセットB");
        }
    }

    public void runSolid() {
        // study.run() は内部で新規ソルバーを生成することがあるため、
        // sol1 を直接 runAll() して確実に sol1/dset1 に結果を格納するのだ
        model.sol(SOL_SOLID).runAll();
    }

    public void runLevelset() {
        // 同様に sol2 を直接実行するのだ
        model.sol(SOL_LS).runAll();
    }
}