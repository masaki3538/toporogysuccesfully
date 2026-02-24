package org.example;

import com.comsol.client.interfaces.s;
import com.comsol.model.*;
import com.comsol.model.util.*;

import org.example.levelset.LevelsetPDE;
import org.example.levelset.Levelsetparam;
import org.example.material.Isotropic;
import org.example.model.Geometry;
import org.example.physics.Physics;
import org.example.variable.Variableparam;
import org.example.levelset.Pdeparam;
import org.example.study.Study;
import org.example.roop.Mainroop;

public class Main {
    public static void main(String[] args) {
        try {
            // COMSOLサーバーに接続
            ModelUtil.connect("localhost", 2036);

            // メモリ上のモデルタグ一覧（tags）を取得してチェックするのだ
            String[] tags = ModelUtil.tags();
            boolean exists = false;
            for (String s : tags) {
                if (s.equals("TopologyOptimization")) {
                    exists = true;
                    break;
                }
            }

            // もしメモリ上に同じ名前のモデルがあれば、完全に消去して「本当の0」にするのだ
            if (exists) {
                ModelUtil.remove("TopologyOptimization");
            }

            Model model = ModelUtil.create("TopologyOptimization");
            model.component().create("comp1", true);

            // ジオメトリ作成(コンポーネント1>ジオメトリ1)
            Geometry geo = new Geometry();
            geo.setupGeometry(model);

            // 積分演算子(コンポーネント1>定義>積分1)
            model.component("comp1").cpl().create("intop1", "Integration").selection().all();

            // 境界条件の設定(コンポーネント1>固体力学)
            Physics phy = new Physics();
            phy.setupPhysics(model);

            // レベルセットPDEの設定(コンポーネント1>定義>PDE1)
            LevelsetPDE levPDE = new LevelsetPDE(model);
            levPDE.createInterface();

            // レベルセットパラメータ追加(グローバル定義>パラメータ1)
            Levelsetparam lev = new Levelsetparam(0.001, 0.5, 1.0E-4);
            lev.setupparameters(model);

            // レベルセットPDFパラメータ追加
            Pdeparam pde = new Pdeparam(1.0, 0.5, 0.7);
            pde.setupparameters(model);

            // 材料パラメータ追加(グローバル定義>パラメータ1)
            Isotropic iso = new Isotropic(1e11, 0.3);
            iso.setupparameters(model);

            // スタディの設定(スタディ1,スタディ2)
            Study study = new Study(model);
            study.setup();

            // 変数パラメータ追加(コンポーネント1>定義>変数1)
            Variableparam var = new Variableparam();
            var.setupVariables(model);

            levPDE.setupEquation(); // SOURCE_TERM (sol1参照) が成功！

            // メッシュ作成(コンポーネント1>メッシュ1)
            model.component("comp1").mesh().create("mesh1");
            model.component("comp1").mesh("mesh1").run();

            // --- 実行と検証フェーズ ---
            System.out.println("Starting Topology Optimization...");
            System.out.println("--- Single Step Verification Start ---");

            // 1. 構造解析を実行（sol1 / dset1 が更新されるのだ）
            study.runSolid();

            // ★ここで AbsTd1 を「数式」に書き換える（sol1 にデータがあるのでエラーにならない！）
            model.component("comp1").variable("var1")
                    .set("AbsTd1", "withsol('sol1', intop1(TD1_local) / intop1(1.0))");

            // dset1が存在するか確認し、なければsol1を直接使用
            String strainDataset = model.result().dataset().index("dset1") >= 0 ? "dset1" : "sol1";

            // sol1に紐付いた dset1 を使用して評価
            var evalStrain = model.result().numerical().create("eval_strain", "Interp");
            evalStrain.set("data", strainDataset);
            evalStrain.set("expr", "solid.eXX");
            evalStrain.set("coord", new double[][] { { 0.5 }, { 0.22 } });

            // getData() は 2次元配列 [点][成分] を返すので、[0][0] を指定するのだ
            double[][][] strainData = evalStrain.getData();
            if (strainData != null && strainData.length > 0 && strainData[0].length > 0 && strainData[0][0].length > 0) {
                // ここで [0][0] を指定することで数値が出るのだ！
                System.out.printf("Step 1 - solid.eXX (sol1) at (0.5, 0.22): %.10e\n", strainData[0][0][0]);
            } else {
                System.out.println("Warning: No strain data retrieved from " + strainDataset);
            }
            model.result().numerical().remove("eval_strain");

            // 2. レベルセット更新を実行
            study.runLevelset();

            // ls_dset は Study.createLevelsetStudy() で sol2 に紐付いて作成済みなのだ
            // u2 はCOMSOLが自動付与したレベルセットPDEのフィールド変数名なのだ
            // （solid の "u" と衝突するため u2 に自動リネームされる）
            var evalPhi = model.result().numerical().create("eval_phi", "Interp");
            evalPhi.set("data", "ls_dset");
            evalPhi.set("expr", "u2");
            evalPhi.set("coord", new double[][] { { 0.5 }, { 0.22 } });
            double[][][] phiData = evalPhi.getData();
            if (phiData != null && phiData.length > 0 && phiData[0].length > 0 && phiData[0][0].length > 0) {
                System.out.printf("Step 2 - u2/phi (sol2) at (0.5, 0.22): %.10f\n", phiData[0][0][0]);
            } else {
                System.out.println("Warning: No u2 data retrieved from ls_dset");
            }
            model.result().numerical().remove("eval_phi");

            System.out.println("--- Verification End ---");

            // --- 最適化ループ実行 ---
            Mainroop loop = new Mainroop(model, study, 100);
            loop.optimize();

            // --- φ=0等高線プロット作成 ---
            var pg = model.result().create("pg_topo", "PlotGroup2D");
            pg.label("Topology (phi=0 contour)");
            pg.set("data", "ls_dset");

            // 材料/ボイド面（chiV: φ>0=1=材料, φ<0=0=ボイド）
            var surf = pg.create("surf1", "Surface");
            surf.set("expr", "comp1.chiV");
            surf.set("rangecoloractive", true);
            surf.set("rangecolormin", "0");
            surf.set("rangecolormax", "1");
            surf.set("colortable", "GrayScale");
            surf.label("Material density (chiV)");

            // φ=0の輪郭線（構造の境界）
            var cnt = pg.create("cnt1", "Contour");
            cnt.set("expr", "u2");
            cnt.set("levelmethod", "levels");
            cnt.set("levels", "0");
            cnt.set("coloring", "uniform");
            cnt.set("color", "red");
            cnt.label("phi=0 boundary");

            System.out.println("Result plot 'pg_topo' created.");

            // 保存と終了
            model.save("TopologyResult_new.mph");
            System.out.println("\nModel created and saved successfully!");

        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            // 接続終了
            ModelUtil.disconnect();
        }
    }
}
