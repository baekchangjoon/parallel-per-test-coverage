# 구현 계획: 배치 리스너 · 스케줄 실행의 테스트별 귀속 (BSA)

- 설계: [`../specs/2026-12-22-batch-and-scheduled-attribution-design.md`](../specs/2026-12-22-batch-and-scheduled-attribution-design.md)
- 기준 커밋: `5e1c381`
- 상태: **개정 2, 구현됨** — 외부 리뷰 반영(설계 9장의 표가 항목별 처리 기록이다)

**목표:** 메시지에 심은 id로 가르는 방식을 배치 리스너까지 넓히고, 스케줄 실행의 커버리지를 따로 남겨
테스트 시간 구간으로 가져온다.

**구조:** 공통 기반은 `TestStore`의 비-핫패스 병합(`mergeFrom`, 진행 중 출처)이다. 배치는
`MessagingAdvice`에 배치용 진입·종료를 더한다. 스케줄은 새 패키지 `io.pjacoco.agent.schedule`에
캡처(`ScheduledRunRecorder`)와 위빙(`ScheduleInboundActivator`)을 두고, 귀속은 레지스트리의 테스트 종료
경로와 `TraceMergeMain`에 붙인다.

## 전역 제약

- **Java 8 호환:** `agent`와 테스트킷의 main 소스는 Java 8 API만 쓴다. 기존 코드 관례(익명 클래스,
  `new ArrayList<String>()`)를 따른다. 과제 13에서 `javac --release 8`로 확인한다.
- **핫패스 무변경:** `CoverageBridge.recordCoverage`와 `TestStore.record`를 고치지 않는다.
  `HotPathGuardTest`의 고정 해시가 그대로여야 한다.
- **앱 비파괴:** 새 advice는 `suppress = Throwable.class`, 새 공개 진입점은 모든 `Throwable`을 삼킨다.
- **후방호환:** 기존 메서드 서명과 `Metrics.summary` 기존 키·순서를 바꾸지 않는다. 사이드카 새 필드는
  값이 있을 때만 쓴다. `CoverageControl.activate/deactivate` 서명은 계약이므로 그대로 둔다.
- **의존성:** 에이전트 main은 Spring·Kafka·AMQP·Quartz에 컴파일·런타임 의존을 추가하지 않는다(리플렉션).
- **수용 테스트 이름:** `@DisplayName("BSA-REQ-0XX: …")`.
- **빌드:** 이 환경에서 `repo.maven.apache.org`가 429를 내면 `repo1.maven.org`를 쓰는 init 스크립트로
  우회한다(저장소 설정은 바꾸지 않는다).
- **작업 단위:** 과제마다 테스트를 함께 쓰고, 통과시킨 뒤 커밋한다.

## 과제

### 과제 1: `TestStore` 병합 · 진행 중 출처 · 귀속 표시 필드

**REQ:** BSA-REQ-003, 005, 020, 022

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/store/TestStore.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/store/TestStoreMergeTest.java`

**내용**
- `mergeFrom(Map<Long, ClassProbes>)`: classId별 OR. 길이가 다르면 건너뜀. 새 클래스면 배열을 복사.
  `firstProbeAtMillis`가 0이면 채우고 `writes`를 올림.
- `attachLiveSource(TestStore)`, `detachLiveSource(TestStore)`(붙어 있었으면 true),
  `absorbLiveSources()`(붙어 있는 것의 스냅샷 병합 + `sharedBatches` 증가 + 닫힘 표시).
- 필드와 접근자: `claimsScheduled`, `sharedBatches`, `scheduledRuns`, `scheduledShapes`,
  `scheduledRunsTruncated`. `continueFrom`은 바꾸지 않는다.

**테스트**
- 빈 store에 병합하면 스냅샷과 같다. 겹치는 클래스는 OR된다. probe 수가 다른 classId는 건너뛴다.
- 병합 후 `writes()`가 늘고 `firstProbeAtMillis()`가 0이 아니다. 원본 배열을 바꿔도 store는 그대로다.
- `absorbLiveSources` 뒤 `detachLiveSource`는 false이고 `sharedBatches`는 1이다(이중 집계 없음).
- 닫힌 store에 `attachLiveSource`해도 예외가 없고 무시된다.

### 과제 2: 메트릭과 사이드카 필드

**REQ:** BSA-REQ-003, 015, 022

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/observability/Metrics.java`,
  `agent/src/main/java/io/pjacoco/agent/output/ExecWriter.java` (`buildSidecarJson`)
- 수정: `agent/src/test/java/io/pjacoco/agent/observability/MetricsTest.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/output/ExecWriterAttributionFieldsTest.java`

**내용**
- `Metrics`: `mixedBatches`, `scheduledRuns`, `scheduledShapes`, `scheduledShapeOverflow`,
  `scheduledRunsMerged`. `summary()` 끝에 덧붙인다.
- 사이드카: `sharedBatches`, `scheduledRuns`, `scheduledShapes`는 0보다 클 때만,
  `scheduledRunsTruncated`는 true일 때만.
- `ExecWriter.writeSnapshot(Path dir, String stem, Map<Long, ClassProbes> snap, long start, long stop)`
  추가(임시 파일 → 원자적 이동, 기존 `target` 경로 검사 재사용). 과제 6이 쓴다.

**테스트**
- 새 카운터가 summary에 나오고 기존 키의 순서가 그대로다.
- 값이 없으면 사이드카에 필드가 없고, 있으면 있다.
- `writeSnapshot`이 읽을 수 있는 exec를 쓰고, 디렉터리 밖으로 나가는 stem을 거부한다.

### 과제 3: 배치 결정 로직 `MessagingAdvice.activateBatch`

**REQ:** BSA-REQ-002, 003, 004, 005, 006

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/inbound/messaging/MessagingAdvice.java`
- 추가: `agent/src/test/java/io/pjacoco/agent/inbound/messaging/MessagingBatchAdviceTest.java`

**내용**
- `activateBatch(Object batch)` / `deactivateBatch(Object[] state)`: 설계 4.2의 1~7단계.
- 스레드별 "공유 귀속 진행 중" 표시(ThreadLocal).
- 배치용 advice는 내부 클래스 `MessagingAdvice.Batch`.
- 기존 `activate`/`deactivate`/`readHeader`는 바꾸지 않는다. `find`는 스케줄 advice가 쓰도록 `public`으로.

**테스트**
- 같은 키 3건: 호출 중 그 store가 pinned, 종료 후 복원.
- 키 A·B 섞임: 호출 중 임시 store. 종료 후 probe가 A와 B에 모두 있고 `sharedBatches`가 각각 1,
  `mixedBatches`가 1.
- 헤더 없는 레코드만: `null`, 컨텍스트 무변. 헤더 있는 것 + 없는 것: 있는 것만으로 결정.
- 미등록 키만(strict): blocked, 종료 후 복원.
- 등록된 A + 미등록 X: 임시 store, 종료 후 A에만 병합(BSA-REQ-003의 계약).
- 등록된 A + 안전하지 않은 키: blocked, A에 아무것도 병합되지 않음, `unsafeTestKeys` 증가.
- 섞인 배치 처리 중 A가 stop됨: A의 exec에 stop 시점까지의 probe가 있고, 종료 시 A는 다시 집계되지 않으며
  B는 전부 받는다.
- 공유 귀속 중 중첩 `activateBatch`: `null`, `mixedBatches`가 1에서 늘지 않음.
- 리스너가 예외를 던져도 병합과 복원이 일어난다. 빈 리스트·`null`·`Iterable`이 아닌 값: `null`.

### 과제 4: 배치 리스너 위빙

**REQ:** BSA-REQ-001

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/inbound/messaging/MessagingInboundActivator.java`
- 수정: `agent/src/integrationTest/java/sample/messaging/MessagingListeners.java`,
  `agent/src/integrationTest/java/io/pjacoco/agent/it/MessagingWeaveIT.java`

**내용**
- AMQP 배치 타입 2개를 타입 목록에 추가하고 `declaresMethod`를 `onMessage` 또는 `onMessageBatch`로 넓힌다.
- 배치 메서드 매처: Kafka `GenericMessageListener` 하위 타입의 `onMessage`(첫 인자 `List` 또는
  `ConsumerRecords`), AMQP 배치 타입의 `onMessageBatch`(첫 인자 `List`). 추상·브리지 제외.

**테스트** (실제 라이브러리 타입 구현 픽스처)
- Kafka 배치 리스너 4종(1·2·2·3인자)과 `ConsumerRecords` 인자: 헤더의 테스트 아래에서 실행되고 복원.
- AMQP `onMessageBatch(List)`와 `onMessageBatch(List, Channel)`.
- 기존 레코드 리스너 케이스가 그대로 통과한다.

### 과제 5: 에이전트 옵션

**REQ:** BSA-REQ-010, 014, 021

**파일**
- 수정: `agent/src/main/java/io/pjacoco/agent/AgentOptions.java`,
  `agent/src/test/java/io/pjacoco/agent/AgentOptionsParseWarningsTest.java` (26 → 29)
- 추가: `agent/src/test/java/io/pjacoco/agent/AgentOptionsScheduleTest.java`

**내용**
- `scheduleCapture()`, `scheduleAttributionAll()`, `scheduleCoalesceGapMillis()`.
- 잘못된 값은 `parse()` 안에서 경고를 넣고 접근자는 기본값을 돌려준다.

### 과제 6: 스케줄 캡처 `ScheduledRunRecorder`

**REQ:** BSA-REQ-011 ~ 017, 041

**파일 (추가)**
- `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleNames.java`
- `agent/src/main/java/io/pjacoco/agent/schedule/ShapeHasher.java`
- `agent/src/main/java/io/pjacoco/agent/schedule/ScheduledRunRecorder.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/store/TestStoreRegistry.java` — `discardIfEmpty(TestStore)`
  (맵의 값이 그 객체이고 비어 있을 때만 제거)
- 테스트: `agent/src/test/java/io/pjacoco/agent/schedule/ScheduleNamesTest.java`, `ShapeHasherTest.java`,
  `ScheduledRunRecorderTest.java`

**공개 표면**
```java
public ScheduledRunRecorder(Path outputDir, ExecWriter writer, Metrics metrics, AgentLog log,
                            LongSupplier clock, long coalesceGapMillis, boolean attributeAll,
                            TestStoreRegistry registryOrNull)
public Run begin(String jobName)          // null이면 아무것도 하지 않음
public void end(Run run)
public void flushIndex()                  // 데몬과 close
public void close()
// ScheduleAttribution 구현은 과제 7
```
상수: `MAX_SHAPES = 1024`, `MAX_INTERVALS = 65536`, `SEGMENT_LINES = 125_000`, `MAX_SEGMENTS = 8`.
테스트가 작은 값으로 돌릴 수 있게 패키지 전용 생성자로 주입한다.

**테스트** (가짜 시계, `@TempDir`)
- `ScheduleNames`: 서로 다른 긴 이름이 같은 접두사로 잘려도 stem이 다르다. CGLIB 접미사가 떨어진다.
  `..`와 맨 앞 `.`이 남지 않는다. null·빈 이름은 `unknown-…`. 결과가 `TestKeys.isSafeExternalKey`를 통과한다.
- `begin`/`end` 컨텍스트: 없음 → 고정 후 지움. 제어 평면 store → `null`. `trace`뿐인 store → 넘겨받고 복원.
  비어 있는 `trace` store → 레지스트리에서 빠짐. pinned·blocked → `null`.
- 실행 store가 `registry.activeSnapshot()`에 나타나지 않는다.
- 같은 probe의 두 실행은 exec 하나, 다르면 둘. probe가 없는 실행은 파일도 구간도 없다.
- 잇기: gap 이하면 하나, 넘으면 둘, 모양이 바뀌면 둘. 순서가 바뀌어 끝난 겹친 실행은 `[min, max]` 하나.
- 넓어진 구간은 꼬리로 가서, 구간 상한을 넘겨도 밀려나지 않고 `truncatedBefore`가 뒤로 가지 않는다.
- 색인 파일: 줄 형식, 넓어진 구간의 재기록, 세그먼트 넘김, 9번째에서 가장 오래된 세그먼트 삭제와
  `#dropped-before` 줄.
- 모양 상한을 넘으면 `overflow-<jvm>` 하나에 합쳐지고, 서로 다른 overflow 모양 둘의 합집합이 파일에 있다.
- 첫 exec 쓰기가 실패한 모양은 다음 `flushIndex`에서 다시 쓰인다.
- `end`와 병합의 경합(래치로 순서 고정): 실행이 빠지지도 두 번 세어지지도 않는다. `close` 뒤의 `end`는
  아무것도 하지 않는다.
- 출력 디렉터리를 만들 수 없어도 예외가 없고 메모리 색인은 동작한다.
- 여러 스레드의 동시 `begin`/`end` 뒤 구간 수와 모양 수가 맞다.

### 과제 7: 에이전트 안 귀속

**REQ:** BSA-REQ-020, 021, 022

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleAttribution.java`
- 수정: `ScheduledRunRecorder`(인터페이스 구현), `TestStoreRegistry`(`setScheduleAttribution`,
  `claimScheduled(String)`, 종료 경로의 `closing(store, explicitStop)`), `ControlEndpoint`(`scheduled=true`),
  `CoverageControl`(`claimScheduled`)
- 테스트: `agent/src/test/java/io/pjacoco/agent/schedule/ScheduledAttributionTest.java`,
  `ControlEndpointTest`·`CoverageControlTest`에 케이스 추가

**테스트**
- 표시한 테스트: 겹치는 실행의 probe가 stop된 exec에 있고 사이드카에 `scheduledRuns`·`scheduledShapes`.
- 표시하지 않은 테스트(`optin`)는 병합되지 않고, `all`이면 병합된다.
- 경계: 시작 전에 끝난 실행과 stop 뒤에 시작한 실행은 제외, 같은 시각이면 포함.
- 실행 중인 실행의 스냅샷이 병합되고 `scheduledRuns`에 들어간다(probe가 없으면 세지 않음).
- 테스트 자신의 probe가 없어도 스케줄 probe가 있으면 버려지지 않는다.
- 테스트 시작이 `truncatedBefore` 이하면 `scheduledRunsTruncated=true`.
- 겹치는 두 테스트가 모두 표시했으면 둘 다 받는다.
- 종료 훅 덤프: `all`이어도 `trace` 출처 store에는 병합되지 않고, `control` 출처 store에는 병합된다.
- 스케줄 캡처가 꺼져 있으면 기존 stop 결과와 같다.
- `start?scheduled=true`가 플래그를 세운다. `claimScheduled`는 미등록 testId를 조용히 무시한다.

### 과제 8: 스케줄 진입점 위빙과 부트스트랩 연결

**REQ:** BSA-REQ-010, 011, 041

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/schedule/ScheduleAdvice.java`(내부 클래스 `Spring`, `Quartz`),
  `ScheduleInboundActivator.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/Bootstrap.java`(recorder 생성, 레지스트리 연결, 위빙, flush
  데몬, 설계 4.6의 종료 순서), `agent/build.gradle.kts`(`integrationTestImplementation("org.quartz-scheduler:quartz:2.3.2")`)
- 추가: `agent/src/integrationTest/java/sample/schedule/ScheduleFixtures.java`,
  `agent/src/integrationTest/java/io/pjacoco/agent/it/ScheduleWeaveIT.java`

**테스트** (ByteBuddy self-attach)
- 실제 `ScheduledMethodRunnable.run()`: 실행 중 컨텍스트가 스케줄 store, 잡 이름이 `<클래스>#<메서드>`.
- 추상 상위 클래스가 `final execute`를 선언하고 하위가 `executeInternal`을 구현한 Quartz 잡: 위빙되고
  구간이 하나만 남는다. `Job`을 직접 구현한 클래스도 위빙된다.
- 테스트 스레드에 제어 평면 컨텍스트가 있는 채로 `run()`을 부르면 그 테스트에 기록된다.
- `run()` 안에서 트레이서 scope가 열려도 컨텍스트가 스케줄 store로 유지된다. `run()` 바깥에서 scope가
  열린 채로 들어오면 넘겨받는다(`TraceScopeBridge.onScopeEnter/onScopeExit`를 직접 불러 흉내 낸다).

### 과제 9: 리포트 시점 귀속

**REQ:** BSA-REQ-030, 031

**파일**
- 추가: `agent/src/main/java/io/pjacoco/agent/output/ScheduledWindowMerger.java`
- 수정: `agent/src/main/java/io/pjacoco/agent/output/TraceMergeMain.java`
- 테스트: `agent/src/test/java/io/pjacoco/agent/output/ScheduledWindowMergerTest.java`, `TraceMergeMainTest`

**테스트**
- 겹치는 구간의 모양만 병합된다. 여러 서비스 디렉터리가 각각 처리된다.
- 기존 `<testId>.exec`가 있으면 OR되고 없으면 생긴다. 리포트 디렉터리가 없어도 만들어진다.
- 슬랙 경계. 같은 testId의 여러 창은 합집합. 창이 디렉터리면 그 안의 `*.tsv` 전부.
- `../x`, 절대경로, 제어문자, 200바이트 초과 testId와 exec 이름은 건너뛰고 디렉터리 밖에 파일이 생기지 않는다.
- 색인이 가리키는 exec가 없거나 손상돼도 계속한다. `#dropped-before`가 창에 걸리면 경고 수가 오른다.
- `_scheduled/`가 없으면 아무 일도 하지 않는다. 옵션이 없으면 출력이 기존과 같다.
- `--test-windows` 경로 없음 → 1. `--schedule-slack-ms abc`·음수 → 2.

### 과제 10: 테스트킷

**REQ:** BSA-REQ-021, 032, 042

**파일**
- 수정: `testkit-core/src/main/java/io/pjacoco/testkit/Pjacoco.java`,
  `testkit-core/src/main/java/io/pjacoco/testkit/inprocess/InProcessBridge.java`
- 추가: `testkit-junit5/src/main/java/io/pjacoco/testkit/junit5/CoversScheduled.java`
- 수정: `testkit-junit5/.../PjacocoExtension.java`, `PjacocoInProcessExtension.java`
- 테스트: `testkit-core`의 `PjacocoWindowsTest`(추가), 기존 테스트 파일에 케이스 추가

**테스트**
- 표시한 테스트만 `scheduled=true`를 보내고 창 한 줄을 쓴다. 표시하지 않으면 요청과 파일이 기존과 같다.
- 제어 URL이 없어도 창이 기록된다. 디렉터리가 없으면 만든다.
- 여러 스레드가 동시에 stop해도 줄이 깨지지 않고 시작·끝 짝이 맞다. 탭·개행이 든 testId는 쓰지 않는다.
- `claimScheduled`가 없는 구버전 `CoverageControl`(테스트용 가짜)에서도 `activate`/`deactivate`가 동작한다.

### 과제 11: 포크 E2E

**REQ:** BSA-REQ-002, 003, 020 (실제 shaded jar)

**파일 (추가)**
- `agent/src/integrationTest/java/sample/schedule/BsaChild.java`
- `agent/src/integrationTest/java/io/pjacoco/agent/it/BatchAndScheduleForkedE2E.java` (`@Tag("e2e")`)

**내용** (옵션: `unattributedExec=true,testKeyHeader=X-Test-Id,scheduleCapture=true`)
- 순차: 표시한 테스트 하나가 활성인 동안 실제 Spring `@Scheduled` 잡이 돈다 → 잡의 표시 클래스가 그
  테스트 exec에 있다.
- 병렬: 표시한 테스트와 표시하지 않은 테스트가 함께 활성 → 표시한 쪽에만 있다.
- Kafka 배치, 키 하나: 그 테스트 exec에 있다(다른 테스트가 함께 활성이어도).
- Kafka 배치, 키 A·B: 양쪽 exec에 있고 사이드카에 `sharedBatches`.
- `_scheduled/`에 모양 exec와 색인이 있고, 최상위에는 스케줄 exec가 없다.
- 같은 자식을 `scheduleCapture` 없이 돌리면 스케줄 단언이 실패하는 것을 한 번 확인한다.

### 과제 12: 문서

- `README.md`, `README.en.md`: 옵션 표 3개 추가, `testKeyHeader` 행의 배치 문구 교체, 배경 스레드 항목의
  트레이서 권장 수정(요청에서 넘어간 스레드에만 해당), 새 절 "스케줄 실행의 테스트별 귀속", 사이드카 필드.
- `docs/superpowers/requirements/2026-12-18-poc-attribution-fixes.md`의 "알려진 한계"에 이 사이클 링크.

### 과제 13: 전체 회귀

- `./gradlew :agent:test :agent:integrationTest :agent:e2eTest :agent:e2eCondyTest :agent:e2eJakartaTest`
- `./gradlew :testkit-core:test :testkit-junit5:test :testkit-junit4:test :testkit-restassured:test :gradle-plugin:test`
- main 소스가 Java 8 API만 쓰는지 `javac --release 8`로 확인한다(`-PtestJavaVersion=8`은 JDK 8 툴체인을
  내려받아야 해서 이 환경에서 되면 함께 돌린다).
- 실패하면 출력과 함께 보고하고, 원인을 고친 뒤 다시 돌린다.

## 순서와 의존

```
1 ─ 2 ─┬─ 3 ── 4 ──────────────────┐
       └─ 5 ── 6 ── 7 ── 8 ────────┼─ 11 ── 12 ── 13
                         9 ── 10 ──┘
```

## 위험

| 위험 | 대응 |
|---|---|
| 배치 리스너 이중 위빙 | 첫 인자 타입으로 배타적으로 나눔. `MessagingWeaveIT`의 기존 케이스가 회귀 검증 |
| 스케줄 advice가 Spring 6.1+ 구조와 맞지 않음 | 메서드 이름·무인자만 의존. 실행 확인은 Spring 5.3뿐이므로 README 한계에 적음 |
| 종료 훅 순서로 색인 마지막 줄 유실 | 과제 8에서 순서를 고정하고 E2E가 자식 JVM 종료 후 색인을 읽어 확인 |
| 넘겨받은 trace store를 버리다 다른 스레드의 probe 유실 | 비어 있고 맵의 값이 그 객체일 때만, 진입 시점에만 버림 |
| `KNOWN_KEYS` 고정 테스트 | 과제 5에서 29로 다시 고정하고 주석에 이 문서를 적음 |
