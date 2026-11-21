/*
 * UserStatsServiceTest 패리티 골든 파일 생성기.
 * 프론트 aggregateUserStats(src/domains/user/utils/stats.ts)를 fixtures.json에 그대로 돌려 expected.json을 만든다.
 * 프론트 집계 규칙이 바뀌면 다시 돌려 백엔드 UserStatsService와 어긋나는지 확인한다.
 *
 *   FE=../trip-tyche_FE   # 프론트 저장소 경로
 *   $FE/node_modules/.bin/esbuild src/test/resources/user-stats/generate-expected.ts \
 *     --bundle --platform=node --alias:@=$FE/src --outfile=/tmp/user-stats-gen.js
 *   node /tmp/user-stats-gen.js src/test/resources/user-stats/fixtures.json \
 *     > src/test/resources/user-stats/expected.json
 */
import { readFileSync } from 'node:fs';
import { aggregateUserStats } from '@/domains/user/utils/stats';

const fixtures = JSON.parse(readFileSync(process.argv[2], 'utf8'));
const out: Record<string, unknown> = {};
for (const [name, trips] of Object.entries<any[]>(fixtures)) {
  // useUserStats는 tripKey 없는 여행의 media를 조회하지 않고 빈 배열로 둔다.
  out[name] = aggregateUserStats(trips as any, trips.map((t) => (t.tripKey ? t.media : [])));
}
console.log(JSON.stringify(out, null, 1));
