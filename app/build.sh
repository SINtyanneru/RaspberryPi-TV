mkdir -p build/app/

#バージョンが上がるたびにjar名が変わるので、古いjarを消してからビルドし、名前はパターンで拾う
rm -f app/partymode/target/partymode-*-full.jar
(cd app/partymode/ && mvn -q package)

mkdir -p build/app/partymode/
#実行中のアプリのjarをcpで上書きすると壊れることがあるので、別名で置いてからrenameで差し替える
cp app/partymode/target/partymode-*-full.jar build/app/partymode/.main.jar.tmp
mv build/app/partymode/.main.jar.tmp build/app/partymode/main.jar
cp app/partymode/meta.txt build/app/partymode/meta.txt

rm -f app/fontviewer/target/fontviewer-*-full.jar
(cd app/fontviewer/ && mvn -q package)

mkdir -p build/app/fontviewer/
cp app/fontviewer/target/fontviewer-*-full.jar build/app/fontviewer/.main.jar.tmp
mv build/app/fontviewer/.main.jar.tmp build/app/fontviewer/main.jar
cp app/fontviewer/meta.txt build/app/fontviewer/meta.txt
