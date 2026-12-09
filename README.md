# Golf Swing Compare（Android版）

Web版 [golf-swing-compare-web-claude](https://github.com/masaharu0427/golf-swing-compare-web-claude) と同じ手順で、レッスン前後のスイングを同じポジションで並べた比較動画を端末だけで作るアプリです。動画はサーバーに送らず、端末内で処理します（インターネット権限なし）。

## ビルド

GitHub に push すると、GitHub Actions（`.github/workflows/build-apk.yml`）が APK を作ります。Actions の実行結果の「Artifacts」から `GolfSwingCompare-APK` をダウンロードしてインストールしてください。手動実行（workflow_dispatch）もできます。

- Android 10（API 29）以上、arm64 端末
- 骨格解析は MediaPipe Pose Landmarker（`app/src/main/assets/pose_landmarker_heavy.task`、GolfSwing-Android と同じモデル）

## 操作

1. 「レッスン前」「レッスン後」それぞれ「ファイルから選ぶ」か「フォトから選ぶ」で動画を選びます（各30秒まで）。動画はアプリ内にコピーされるので、アプリを閉じても次回そのまま続きから作業できます。
2. 撮影方向（正面・後方）と打ち方（右打ち・左打ち）を選びます。
3. 「トリミング・撮影情報」で使用範囲、説明欄（撮影日・コメント）を設定します。
4. 「ポジション調整」で P1〜P10 を選び、左右の ◀ ▶ とスライダーでコマを合わせます。「自動抽出」で候補を自動設定することもできます。
5. 「拡大・位置」で動画ごとに拡大率と表示位置を調整します。
6. 同期ポイント、再生速度、出力画質、繰り返し回数、静止位置・秒数を選び、「比較動画を作成」を押します。プレビューで確認して「比較MP4を保存」（Movies/GolfCompare）または「共有」で生徒に送れます。
7. 「P1〜P10を保存」「表示中のPを保存」で比較静止画（PNG）を Pictures/GolfCompare に保存します。

## Web版との対応

| 項目 | Web版 | Android版 |
| --- | --- | --- |
| 同期（なし・P7・P1/P4/P7/P10・P1〜P10） | timeline.py | Timeline.java（同じ計算。PCHIP補間も同じ） |
| 自動抽出 | pose.py（MediaPipe Pose） | PoseTracker.java + SwingInference.java（同じ判定、MediaPipe Tasks） |
| 合成・説明欄 | video.py Composer | Composer.java |
| 出力 | MP4（H.264・30fps）、GIF、PNG/ZIP | MP4（H.264・30fps・端末のエンコーダー）、PNG（10枚は日時のフォルダにまとめて保存） |
| 出力解像度 | 縮小（640×540以内）／元解像度 | 標準（640×540以内）／高画質（960×960以内） |

- GIF 出力はありません。
- 「元解像度」の代わりに「高画質」があります。スマホの動画エンコーダーは横幅の上限があるため、2本を並べても書き出せる大きさに抑えています。
- フレーム番号は動画の平均フレームレート（上限120fps）で数えます。

## 構成

```
app/src/main/java/jp/golfswing/compare/
  MainActivity.java      画面・操作・前回の作業の復元
  VideoClip.java         動画の情報とコマの取り出し
  SequentialFrames.java  書き出し・解析用の高速デコーダー（GolfSwing-Android から流用）
  Timeline.java          同期の計算（timeline.py の移植）
  SwingInference.java    手の軌道からP1〜P10を推定（pose.py の移植）
  PoseTracker.java       MediaPipe で手と胴体を追跡
  Composer.java          左右の合成と説明欄
  Exporter.java          MP4・PNG の書き出しと保存
```
