#!/usr/bin/env bash
# GSS 서버 시작 스크립트 (서버 폴더에 두고 ./start.sh 로 실행)
# - 콘솔 gss restart now / wait 로 꺼지면 자동으로 다시 켬
# - stop 으로 끄거나 서버가 터지면 다시 켜지 않고 끝남 (터진 원인을 먼저 보도록)
cd "$(dirname "$0")" || exit 1

JAR="paper.jar"   # 서버 jar 파일 이름
MEM="8G"          # RAM (16GB 컴퓨터 기준 8G)

export LANG=C.UTF-8
export GSS_RESTART_LOOP=1   # 플러그인이 "다시 켜 주는 스크립트로 켜졌다"는 걸 아는 표시
while true; do
  rm -f .gss-restart
  java -Xms$MEM -Xmx$MEM -jar "$JAR" --nogui
  if [ -f .gss-restart ]; then
    echo "[start.sh] gss restart → 5초 뒤 다시 켭니다 (멈추려면 Ctrl+C)"
    sleep 5
  else
    echo "[start.sh] 서버가 꺼졌습니다."
    break
  fi
done
