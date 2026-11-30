mkdir -p build/app/

(cd app/partymode/ && mvn -q package)

mkdir -p build/app/partymode/
cp app/partymode/target/partymode-1.11.0-full.jar build/app/partymode/main.jar
cp app/partymode/meta.txt build/app/partymode/meta.txt

(cd app/fontviewer/ && mvn -q package)

mkdir -p build/app/fontviewer/
cp app/fontviewer/target/fontviewer-1.1.0-full.jar build/app/fontviewer/main.jar
cp app/fontviewer/meta.txt build/app/fontviewer/meta.txt
