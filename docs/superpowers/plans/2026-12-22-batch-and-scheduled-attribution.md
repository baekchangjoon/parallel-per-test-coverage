# 구현 계획: 배치 리스너 · 스케줄 실행의 테스트별 귀속 (BSA)

- 설계: [`../specs/2026-12-22-batch-and-scheduled-attribution-design.md`](../specs/2026-12-22-batch-and-scheduled-attribution-design.md)
- 기준 커밋: `5e1c381`
- 상태: **리뷰 전 초안**

**목표:** 메시지에 심은 id로 가르는 방식을 배치 리스너까지 넓히고, 스케줄 실행의 커버리지를 따로 남겨
테스트 시간 구간으로 가져온다.

**구조:** 공통 기반은 `TestStore.mergeFrom`(비-핫패스 OR 병합) 하나다. 배치는 `MessagingAdvice`에
배치용 진입·종료를 더한다. 스케줄은 새 패키지 `io.pjacoco.agent.schedule`에 캡처(`ScheduledRunRecorder`)와
위빙(`ScheduleInboundActivator`)을 두고, 귀속은 레지스트리의 stop 경로와 `TraceMergeMain`에 붙인다.

## 전역 제약

- **Java 8 호환:** `agent`와 테스트킷의 main 소스는 source/target 1.8이다. 람다·`var`·`List.of` 금지
  여부는 기존 코드 관례(익명 클래스, `new ArrayList<String>()`)를 따른다.
- **핫패스 무변경:** `CoverageBridge.recordCoverage`와 `TestStore.record`를 고치지 않는다.
  `HotPathGuardTest`의 고정 해시가 그대로여야 한다.
- **앱 비파괴:** 새 advice는 `suppress = Throwable.class`, 새 공개 진입점은 모든 `Throwable`을 삼킨다.
- **후방호환:** 기존 메서드 서명과 `Metrics.summary` 기존 키·순서를 바꾸지 않는다. 사이드카 새 필드는
  값이 0보다 클 때만 쓴다. `CoverageControl.activate/deactivate` 서명은 계약이므로 그대로 둔다.
- **의존성:** 에이전트 main은 Spring·Kafka·AMQP·Quartz에 컴파일·런타임 의존을 추가하지 않는다
  (리플렉션). `ShadedJarNoTracerDepTest`가 통과해야 한다.
- **수용 테스트 이름:** `@DisplayName("BSA-REQ-0XX: …")`.
- **빌드:** 이 환경에서 `repo.maven.apache.org`가 429를 내면 `repo1.maven.org`를 쓰는 init 스크립트로
  우회한다(저장소 설정은 바꾸지 않는다).
- **작업 단위:** 과제마다 실패하는 테스트를 먼저 쓰고, 통과시킨 뒤 커밋한다.

## 과제

### 과제 1: `TestStore.mergeFrom`과 귀속 표시 필드

**REQ:** BSA-REQ-003, 020, 022

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/store/TestStore.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/store/TestStoreMergeTest.java`

**내용**
- `public void mergeFrom(Map<Long, ClassProbes> snapshot)`: classId별 OR. 길이가 다르면 건너뜀. 새
  클래스면 배열을 복사해 넣음. `firstProbeAtMillis`가 0이면 채우고 `writes`를 올림.
- 필드와 접근자: `claimsScheduled`(volatile boolean), `sharedBatches`·`scheduledRuns`·`scheduledShapes`
  (AtomicInteger), `scheduledRunsTruncated`(volatile boolean).
- `continueFrom`은 바꾸지 않는다(이 필드들은 generation을 넘겨받지 않는다).

**테스트**
- 빈 store에 병합하면 스냅샷과 같아진다.
- 겹치는 클래스는 OR된다(기존 true 유지, 새 true 추가).
- probe 수가 다른 같은 classId는 건너뛰고 예외가 없다.
- 병합 후 `writes()`가 늘고 `firstProbeAtMillis()`가 0이 아니다.
- 원본 스냅샷 배열을 바꿔도 store가 변하지 않는다(복사 확인).

### 과제 2: 메트릭과 사이드카 필드

**REQ:** BSA-REQ-003, 015, 022

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/observability/Metrics.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/output/ExecWriter.java` (`buildSidecarJson`)
- 수정: `agent/src/test/java/io/pjacoco/agent/observability/MetricsTest.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/output/ExecWriterAttributionFieldsTest.java`

**내용**
- `Metrics`: `mixedBatches`, `scheduledRuns`, `scheduledShapes`, `scheduledShapeOverflow`,
  `scheduledRunsMerged`. `summary()` 끝에 같은 이름으로 덧붙인다.
- 사이드카: `sharedBatches`, `scheduledRuns`, `scheduledShapes`는 0보다 클 때만,
  `scheduledRunsTruncated`는 true일 때만 쓴다.

**테스트**
- 새 카운터가 summary에 `이름=값`으로 나오고, 기존 키의 순서가 그대로다.
- 값이 0이면 사이드카에 필드가 없고, 0보다 크면 있다.

### 과제 3: 배치 결정 로직 `MessagingAdvice.activateBatch`

**REQ:** BSA-REQ-002, 003, 004

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/inbound/messaging/MessagingAdvice.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/inbound/messaging/MessagingBatchAdviceTest.java`

**내용**
- `public static Object[] activateBatch(Object batch)`와 `public static void deactivateBatch(Object[] state)`.
  상태 배열은 `{이전 store, 이전 pinned, 임시 store 또는 null, 병합 대상 TestStore[] 또는 null}`.
- 설계 4.2의 1~6 단계를 그대로 구현한다. `batch`가 `Iterable`이 아니면 `null`을 돌려준다.
- 기존 `activate`/`deactivate`/`readHeader`는 바꾸지 않는다.
- 배치용 advice는 내부 클래스 `MessagingAdvice.Batch`에 둔다(`@Advice.OnMethodEnter`/`Exit`가 클래스당
  한 쌍이기 때문이다).

**테스트** (가짜 레코드: `headers().lastHeader(name).value()` 모양의 테스트용 클래스)
- 같은 키 3건: 호출 중 컨텍스트가 그 store이고 pinned, 종료 후 이전 컨텍스트로 복원.
- 키 A·B 섞임: 호출 중 컨텍스트는 A도 B도 아닌 임시 store. 종료 후 임시 store의 probe가 A와 B 양쪽에
  있고 `sharedBatches`가 각각 1, `mixedBatches`가 1.
- 헤더 없는 레코드만: 반환값 `null`, 컨텍스트 무변.
- 헤더 있는 레코드 + 없는 레코드: 있는 것만으로 결정.
- 등록 안 된 키만(strict): blocked, 종료 후 복원.
- 등록된 키 A + 등록 안 된 키 X: 키가 2개이므로 임시 store, 종료 후 A에만 병합.
- 안전하지 않은 키(`../x`): `unsafeTestKeys` 증가, 그 키는 대상에서 빠짐.
- 리스너가 예외를 던져도 병합과 복원이 일어난다.
- 빈 리스트, `null`, `Iterable`이 아닌 값: `null`.

### 과제 4: 배치 리스너 위빙

**REQ:** BSA-REQ-001

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/inbound/messaging/MessagingInboundActivator.java`
- 수정: `agent/src/integrationTest/java/sample/messaging/MessagingListeners.java` (픽스처 추가)
- 수정: `agent/src/integrationTest/java/io/pjacoco/agent/it/MessagingWeaveIT.java`

**내용**
- 타입 목록 추가: Kafka 배치는 기존 `GenericMessageListener`로 이미 타입이 잡히므로 메서드 매처만 추가.
  AMQP는 `org.springframework.amqp.core.BatchMessageListener`,
  `org.springframework.amqp.rabbit.listener.api.ChannelAwareBatchMessageListener`를 타입 목록에 추가하고
  `declaresMethod(named("onMessage").or(named("onMessageBatch")))`로 넓힌다.
- 배치 메서드 매처: (`onMessage` 이고 첫 인자가 `java.util.List` 또는
  `org.apache.kafka.clients.consumer.ConsumerRecords`) 또는 (`onMessageBatch` 이고 첫 인자가
  `java.util.List`). 추상·브리지 제외, 인자 1~3개.
- 첫 인자가 `List`인 `onMessage`는 선언 타입이 Kafka `GenericMessageListener` 하위일 때만 잡는다
  (transform에서 타입 매처를 나눠 두 번 등록한다).

**테스트** (실제 라이브러리 타입 구현 픽스처)
- Kafka `BatchMessageListener`(1인자), `BatchAcknowledgingMessageListener`(2),
  `BatchConsumerAwareMessageListener`(2), `BatchAcknowledgingConsumerAwareMessageListener`(3):
  헤더의 테스트 아래에서 실행되고 종료 후 복원.
- Kafka `ConsumerRecords` 인자를 받는 3인자 `onMessage`.
- AMQP `BatchMessageListener.onMessageBatch(List)`, `ChannelAwareBatchMessageListener.onMessageBatch(List, Channel)`.
- 기존 레코드 리스너 테스트가 그대로 통과한다(이중 위빙으로 컨텍스트가 꼬이지 않는다).

### 과제 5: 에이전트 옵션

**REQ:** BSA-REQ-010, 014, 021

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/AgentOptions.java`
- 수정: `agent/src/test/java/io/pjacoco/agent/AgentOptionsParseWarningsTest.java` (26 → 29)
- 추가: `agent/src/test/java/io/pjacoco/agent/AgentOptionsScheduleTest.java`

**내용**
- `scheduleCapture()` 기본 false.
- `scheduleAttributionAll()`: `scheduleAttribution`이 `all`이면 true. 기본값 `optin`. 그 밖의 값은
  `optin`으로 보고 `parseWarnings`에 경고를 넣는다.
- `scheduleCoalesceGapMillis()` 기본 1000, 음수는 0으로.

### 과제 6: 스케줄 캡처 `ScheduledRunRecorder`

**REQ:** BSA-REQ-011, 012, 013, 014, 015, 041

**파일 (추가)**
- `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleNames.java` — 잡 이름을 파일 stem으로 변환
- `agent/src/main/java/io/pjacoco/agent/schedule/ShapeHasher.java` — 스냅샷 → 12자리 hex
- `agent/src/main/java/io/pjacoco/agent/schedule/ScheduledRunRecorder.java`
- `agent/src/main/java/io/pjacoco/agent/output/ExecWriter.java` 수정 — `writeSnapshot(Path dir, String stem, Map<Long, ClassProbes> snap, long start, long stop)` 추가(임시 파일 → 원자적 이동, 기존 `target` 경로 검사 재사용)
- 테스트: `agent/src/test/java/io/pjacoco/agent/schedule/ScheduleNamesTest.java`,
  `ShapeHasherTest.java`, `ScheduledRunRecorderTest.java`

**`ScheduledRunRecorder` 공개 표면**
```java
public ScheduledRunRecorder(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                            LongSupplier clock, long coalesceGapMillis)
public Run begin(String jobName)          // null이면 아무것도 하지 않음
public void end(Run run)
public MergeResult mergeInto(TestStore target, long fromMillis, long toMillis)   // 과제 7
public void flushIndex()                  // 데몬·stop·종료 훅
public void close()                       // 실행 중인 실행을 현재 시각으로 닫아 기록 + flushIndex
```
상수: `MAX_SHAPES = 1024`, `MAX_INTERVALS = 65536`, `MAX_INDEX_LINES = 1_000_000`,
디렉터리 `_scheduled`, 색인 파일 `runs-<pid>-<nonce>.tsv`(`DropAttributor`의 pid·nonce 생성 방식을 따른다).

**테스트** (가짜 시계, `@TempDir`)
- 컨텍스트가 없으면 `begin`이 store를 고정하고 `end`가 지운다.
- 제어 평면 store가 컨텍스트에 있으면 `begin`이 `null`이고 컨텍스트가 그대로다.
- `keySource`가 `trace`뿐인 store가 있으면 넘겨받고, `end` 후 그 store로 돌아온다.
- pinned·blocked면 `null`.
- 실행 store는 `registry.activeSnapshot()`에 나타나지 않는다(BSA-REQ-012).
- 같은 probe를 실행한 두 실행은 exec 파일 하나, 다른 probe면 둘.
- probe를 하나도 기록하지 않은 실행은 파일도 구간도 남기지 않는다.
- 같은 모양이고 간격이 기준 이하면 구간 하나, 기준을 넘으면 둘, 모양이 바뀌면 둘.
- `flushIndex` 후 TSV의 줄 형식과 내용. 이어진 구간은 늘어난 끝 시각으로 다시 쓰인다.
- 모양 1,025번째부터 `<job>-overflow`로 합쳐지고 `scheduledShapeOverflow`가 오른다.
- 구간이 65,536개를 넘으면 가장 오래된 것이 밀려나고 `truncatedBefore`가 갱신된다.
- 출력 디렉터리를 만들 수 없어도 `end`가 예외를 던지지 않고 메모리 색인은 동작한다.
- 여러 스레드가 동시에 `begin`/`end`를 반복해도 구간 수와 모양 수가 맞다.

### 과제 7: 에이전트 안 귀속

**REQ:** BSA-REQ-020, 021, 022

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleAttribution.java` (인터페이스:
  `void onTestClosing(TestStore store, long nowMillis)`)
- 수정: `ScheduledRunRecorder` — `mergeInto` 구현, `ScheduleAttribution` 구현(대상 판정 포함)
- 수정: `agent/src/main/java/io/pjacoco/agent/store/TestStoreRegistry.java` — `setScheduleAttribution(..)`,
  `closeForStop`·`stopUnlessEmpty`·`dumpRemainingAsPartial`에서 store를 꺼낸 직후 호출(빈 store 판정 전).
  `start(testId, shardId, commitSha, boolean scheduled)` 오버로드와 `claimScheduled(String testId)` 추가
- 수정: `agent/src/main/java/io/pjacoco/agent/control/ControlEndpoint.java` — `start`의 `scheduled=true`,
  `stop` 처리 전에 recorder `flushIndex()`
- 수정: `agent/src/main/java/io/pjacoco/agent/api/CoverageControl.java` — `claimScheduled(String testId)`
- 테스트: `agent/src/test/java/io/pjacoco/agent/schedule/ScheduledAttributionTest.java`,
  `ControlEndpointTest`·`CoverageControlTest`에 케이스 추가

**테스트**
- 표시한 테스트: 구간이 겹치는 실행의 probe가 stop된 exec에 있고 사이드카에 `scheduledRuns`가 있다.
- 표시하지 않은 테스트(`optin`): 병합되지 않는다. `scheduleAttribution=all`이면 병합된다.
- 테스트 시작 전에 끝난 실행, stop 뒤에 시작한 실행은 병합되지 않는다. 경계가 같은 시각이면 병합된다.
- 테스트 중 실행이 아직 끝나지 않았으면 그 시점 스냅샷이 병합된다.
- 테스트 자신의 probe가 없어도 스케줄 probe가 있으면 빈 store로 버려지지 않는다.
- 색인이 잘려 테스트 시작 시각이 `truncatedBefore`보다 이르면 `scheduledRunsTruncated=true`.
- 겹치는 두 테스트가 모두 표시했으면 둘 다 받는다(D2).
- `scheduleCapture`가 꺼져 있으면(`ScheduleAttribution` 미설정) 기존 stop 동작과 바이트 단위로 같다.
- `POST start?scheduled=true`가 플래그를 세운다. `CoverageControl.claimScheduled`가 등록 안 된 testId에
  예외 없이 무시된다.

### 과제 8: 스케줄 진입점 위빙과 부트스트랩 연결

**REQ:** BSA-REQ-010, 011, 041

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleAdvice.java` (`recorder` 정적 바인딩,
  `enterSpring(Object self)`, `enterQuartz(Object self, Object ctx)`, `exit(Object run)`, 잡 이름 리플렉션)
- 추가: `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleInboundActivator.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/Bootstrap.java` — `scheduleCapture`일 때 recorder 생성,
  `registry.setScheduleAttribution`, 위빙 설치, 1초 주기 데몬 `pjacoco-sched-flush`, 종료 훅에서
  `dumpRemainingAsPartial` **전**에 데몬 정지, **후**에 `recorder.close()`
- 수정: `agent/build.gradle.kts` — `integrationTestImplementation("org.quartz-scheduler:quartz:2.3.2")`
- 추가: `agent/src/integrationTest/java/sample/schedule/ScheduleFixtures.java`,
  `agent/src/integrationTest/java/io/pjacoco/agent/it/ScheduleWeaveIT.java`

**내용**
- Spring: 타입 `named("org.springframework.scheduling.support.ScheduledMethodRunnable")`, 메서드
  `named("run").and(takesNoArguments())`.
- Quartz: `hasSuperType(named("org.quartz.Job"))`, 추상·인터페이스 제외, 메서드
  `named("execute").and(takesArguments(1)).and(takesArgument(0, named("org.quartz.JobExecutionContext")))`,
  브리지 제외. 중첩 호출은 `begin`의 pinned 검사로 한 번만 잡힌다.
- 리플렉션 조회는 `MessagingAdvice.find`의 캐시를 재사용한다(패키지 밖에서 쓰도록 `public`으로 올린다).
- 위빙 실패는 `log.warn("schedule", …)` 후 계속한다.

**테스트** (ByteBuddy self-attach, 기존 IT 방식)
- 실제 `ScheduledMethodRunnable`을 만들어 `run()`: 실행 중 컨텍스트가 스케줄 store, 잡 이름이
  `<클래스>#<메서드>`, 종료 후 `_scheduled/`에 exec와 색인.
- Quartz `Job` 구현의 `execute`: 잡 이름이 `quartz-<키>`. `QuartzJobBean` 모양의 상위 클래스 `execute` →
  하위 `executeInternal` 구조에서 구간이 하나만 남는다.
- 테스트 스레드에 제어 평면 컨텍스트가 있는 채로 `run()`을 부르면 그 테스트에 기록된다.
- Brave `ThreadLocalCurrentTraceContext`로 `run()` 안에서 scope를 열어도 컨텍스트가 스케줄 store로 유지된다.
- `scheduleCapture`가 꺼져 있으면 위빙되지 않는다(컨텍스트 없음, `_scheduled/` 없음).

### 과제 9: 리포트 시점 귀속

**REQ:** BSA-REQ-030

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/output/ScheduledWindowMerger.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/output/TraceMergeMain.java`, `DistributedCoverageMerger.java`,
  `DistributedCollector.java` (창 정보 전달용 오버로드. 기존 서명은 유지)
- 테스트: `agent/src/test/java/io/pjacoco/agent/output/ScheduledWindowMergerTest.java`,
  `TraceMergeMainTest`에 케이스 추가

**내용**
- `ScheduledWindowMerger.merge(Path serviceDir, List<Window> windows, long slackMillis, Path reportServiceDir)`:
  `serviceDir/_scheduled/runs-*.tsv`를 모두 읽고, 창마다 겹치는 줄의 stem을 모아 exec를 OR 병합해
  `reportServiceDir/<testId>.exec`에 쓴다(있으면 읽어서 합친다).
- 창 파일 파서: 줄마다 `start<TAB>end<TAB>testId`. 빈 줄·`#` 줄·형식이 틀린 줄은 건너뛰고 개수를 경고로
  알린다. `testId`는 `TestIdNormalizer.normalize`.
- `TraceMergeMain`: `--test-windows`, `--schedule-slack-ms`. `--test-windows`가 없으면 스케줄 병합을
  하지 않는다. `--map`은 지금처럼 필수로 둔다.

**테스트**
- 겹치는 구간의 모양만 병합된다. 여러 서비스 디렉터리가 각각 처리된다.
- 기존 `<testId>.exec`가 있으면 OR되고, 없으면 새로 생긴다.
- 슬랙 0에서는 안 겹치고 슬랙을 주면 겹치는 경계 사례.
- 같은 testId의 창이 여러 줄이면 합집합.
- 색인이 가리키는 exec가 없으면 건너뛰고 계속한다.
- `_scheduled/`가 없으면 아무 일도 하지 않는다. 옵션이 없으면 출력이 기존과 같다.
- 잘못된 인자(`--schedule-slack-ms abc`)는 종료 코드 2.

### 과제 10: 테스트킷

**REQ:** BSA-REQ-021, 031

**파일**
- 수정: `testkit-core/src/main/java/io/pjacoco/testkit/Pjacoco.java`,
  `testkit-core/src/main/java/io/pjacoco/testkit/inprocess/InProcessBridge.java`
- 추가: `testkit-junit5/src/main/java/io/pjacoco/testkit/junit5/CoversScheduled.java`
- 수정: `testkit-junit5/.../PjacocoExtension.java`, `PjacocoInProcessExtension.java`
- 테스트: 각 모듈의 기존 테스트 파일에 케이스 추가

**내용**
- `Pjacoco.start(testId, shardId, boolean scheduled)`: `&scheduled=true`를 붙이고 시작 시각을 기억한다.
- `Pjacoco.stop`: `scheduled`로 시작했고 `-Dpjacoco.test-windows`가 있으면 한 줄 덧붙인다. 실패는 삼킨다.
- `InProcessBridge.claimScheduled(testId)`: 메서드 조회가 실패하면(구버전 에이전트) 조용히 건너뛴다.
- `@CoversScheduled`: `@Target({TYPE, METHOD})`, `@Retention(RUNTIME)`. 확장은 메서드 → 클래스 순으로 찾는다.

**테스트**
- 표시한 테스트만 `scheduled=true`를 보내고 창 한 줄을 쓴다. 표시하지 않으면 요청과 파일이 기존과 같다.
- 병렬로 stop해도 줄이 깨지지 않는다.
- 탭·개행이 든 testId는 창 파일에 쓰지 않는다.

### 과제 11: 포크 E2E

**REQ:** BSA-REQ-002, 003, 020 (실제 shaded jar)

**파일 (추가)**
- `agent/src/integrationTest/java/sample/schedule/BsaChild.java`
- `agent/src/integrationTest/java/io/pjacoco/agent/it/BatchAndScheduleForkedE2E.java` (`@Tag("e2e")`)

**내용** (설계 1장의 실험을 회귀 테스트로 옮긴다. 옵션:
`unattributedExec=true,testKeyHeader=X-Test-Id,scheduleCapture=true`)
- 순차: 표시한 테스트 하나가 활성인 동안 실제 Spring `@Scheduled` 잡이 돈다 → 잡의 표시 클래스가 그
  테스트 exec에 있다.
- 병렬: 표시한 테스트와 표시하지 않은 테스트가 함께 활성 → 표시한 쪽에만 있다.
- Kafka 배치, 키 하나: 그 테스트 exec에 있다(병렬로 다른 테스트가 활성이어도).
- Kafka 배치, 키 A·B: 양쪽 exec에 있고 사이드카에 `sharedBatches`.
- `_scheduled/`에 모양 exec와 색인이 있고, 최상위에는 스케줄 exec가 없다.
- 같은 자식을 `scheduleCapture` 없이 돌리면 스케줄 단언이 실패하는 것을 한 번 확인하고 PR 설명에 적는다.

### 과제 12: 문서

**파일**
- 수정: `README.md`, `README.en.md`
- 수정: `docs/superpowers/requirements/2026-12-18-poc-attribution-fixes.md`의 "알려진 한계"에 이 사이클
  문서 링크 한 줄

**내용**
- 옵션 표에 3개 추가, `testKeyHeader` 행의 "Kafka 배치 리스너는 아직 대상이 아님"을 새 동작으로 교체.
- "인-프로세스 경로의 제약"의 배경 스레드 항목: 트레이서 권장이 **요청에서 넘어간 스레드**에만 해당하고,
  스케줄 실행은 `scheduleCapture`로 다룬다고 고친다.
- 새 절 "스케줄 실행의 테스트별 귀속": 켜는 법, `@CoversScheduled`, `_scheduled/` 구조,
  `TraceMergeMain --test-windows`, 한계(설계 7장).
- 사이드카 필드 설명에 `sharedBatches`, `scheduledRuns`, `scheduledShapes`, `scheduledRunsTruncated`.

### 과제 13: 전체 회귀

- `./gradlew :agent:test :agent:integrationTest :agent:e2eTest :agent:e2eCondyTest`
- `./gradlew :testkit-core:test :testkit-junit5:test :testkit-junit4:test`
- `HotPathGuardTest`, `ShadedJarNoTracerDepTest`, `ShadedJarContainsApiTest` 통과 확인.
- 기본 옵션으로 기존 `PocAttributionForkedE2E`가 그대로 통과하는지 확인(BSA-REQ-040).
- 실패하면 출력과 함께 보고하고, 원인을 고친 뒤 다시 돌린다.

## 순서와 의존

```
1 ─┬─ 2 ─┬─ 3 ── 4 ───────────────┐
   │     └─ 6 ── 7 ── 8 ──────────┼─ 11 ── 12 ── 13
   └─ 5 ─────────┘    9 ─ 10 ─────┘
```

배치(3·4)와 스케줄(5~10)은 과제 1·2 이후 서로 독립이다. 배치를 먼저 끝내 따로 확인할 수 있다.

## 위험

| 위험 | 대응 |
|---|---|
| 배치 리스너 이중 위빙(레코드 매처와 배치 매처가 같은 메서드를 잡음) | 첫 인자 타입으로 배타적으로 나눔. `MessagingWeaveIT`의 기존 케이스가 회귀 검증 |
| 스케줄 advice가 Spring 6.1+의 `ScheduledMethodRunnable` 구조와 맞지 않음 | 메서드 이름·무인자만 의존. 실행 확인은 Spring 5.3으로만 하므로 README 한계에 적음 |
| 종료 훅 순서로 색인 마지막 줄 유실 | 과제 8에서 순서를 고정하고 E2E가 자식 JVM 종료 후 색인을 읽어 확인 |
| 공유 볼륨에서 여러 JVM이 같은 모양 exec를 동시에 씀 | 내용이 같은 파일이고 임시 파일 → 원자적 이동이라 마지막 쓰기가 이겨도 결과가 같음 |
| `KNOWN_KEYS` 고정 테스트 | 과제 5에서 29로 다시 고정하고 주석에 이 문서를 적음 |
