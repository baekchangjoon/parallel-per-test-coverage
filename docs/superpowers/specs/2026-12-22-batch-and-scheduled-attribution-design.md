# 설계: 배치 리스너 · 스케줄 실행의 테스트별 귀속 (BSA)

- 날짜: 2026-12-22
- 기준 커밋: `5e1c381` (PR #6 머지, v2.1.0 + PoC 귀속 수정)
- 구현 계획: [`../plans/2026-12-22-batch-and-scheduled-attribution.md`](../plans/2026-12-22-batch-and-scheduled-attribution.md)
- REQ 네임스페이스: `BSA-REQ-0XX`
- 상태: **개정 2, 구현됨** — 외부 리뷰(Gemini Neon, GPT Terra) 반영. 항목별 처리는 9장
- 작업 저장소: `baekchangjoon/parallel-per-test-coverage` (사용자 지시). `testseam/pjacoco` v3.0.0으로 옮기는 일은
  이 사이클 밖이며, 옮길 때 옵션 개수·좌표 전제를 다시 확인해야 한다

## 1. 배경: 실측으로 확인한 빈틈

실제 shaded 에이전트를 자식 JVM에 붙여(`unattributedExec=true,testKeyHeader=X-Test-Id`) 실행한 결과다.
각 시나리오 1회 실행, 브로커 없이 리스너를 직접 호출했다.

| 시나리오 | 테스트 exec에 들어감 | 실제로 간 곳 |
|---|---|---|
| 순차, Spring `@Scheduled` | 아니오 | `_single-active` (테스트에는 `droppedProbes`만) |
| 병렬 2개, Spring `@Scheduled` | 아니오 | `_ambiguous` |
| 순차·병렬, Kafka 레코드 리스너 + 헤더 | 예 | — |
| 순차, Kafka **배치** 리스너 + 헤더 | 아니오 | `_single-active` |
| 병렬 2개, Kafka **배치** 리스너 + 헤더 | 아니오 | `_ambiguous` |
| Brave, 스케줄러가 새 trace 생성 | 아니오 | 별도 `<traceId>.exec` (테스트와 매핑 불가) |
| Brave, 스케줄러에 span 없음 | 아니오 | `_ambiguous` |

원인은 두 가지다.

1. **배치 리스너는 위빙 대상이 아니다.** `MessagingInboundActivator.onMessageMethods()`는 첫 인자가
   `ConsumerRecord`/`Message`인 `onMessage`만 잡는다. 배치는 `List<ConsumerRecord>`를 받는다.
2. **스케줄 실행에는 테스트 식별 값을 실어 올 운반체가 없다.** 시계가 실행을 시작시키므로 헤더도
   부모 trace도 없다. 컨텍스트 없는 probe는 `DropAttributor`로 가고, 테스트 exec에는 들어가지 않는다.
   `_single-active` 진단 exec는 JVM 전체에 하나라 테스트별로 나뉘지 않는다.

README의 "배경 스레드 커버리지가 테스트에 귀속돼야 한다면 트레이서 + `traceKeyAutoCreate`"는 요청에서
넘어간 스레드에만 맞고, 스케줄러에는 맞지 않는다(위 표의 Brave 두 행).

## 2. 목표와 비목표

### 목표

- **G1 (메시지):** 메시지에 심은 id로 가르는 기존 방식(`testKeyHeader`)을 배치 리스너까지 넓힌다.
- **G2 (스케줄 캡처):** 스케줄 실행마다 id를 자동 생성해 그 실행의 커버리지를 지정된 위치
  (`<destfile>/_scheduled/`)에 따로 남긴다.
- **G3 (스케줄 귀속):** 테스트의 시간 구간과 겹치는 스케줄 실행의 커버리지를 그 테스트의 exec로 가져온다.
- **G4:** 기능을 켜지 않으면 동작·성능·출력이 지금과 같다. probe 핫패스(`recordCoverage`,
  `TestStore.record`)는 바꾸지 않는다.

### 비목표 (이번 사이클에서 하지 않음)

- SUT가 발행하는 메시지로 테스트 id 옮기기(outbound 전파). 테스트가 직접 메시지를 보내거나,
  앱·트레이서가 헤더를 옮겨 주는 경우만 대상이다.
- 리스너 인터페이스를 거치지 않는 소비자: 직접 `KafkaConsumer.poll()` 루프, Spring Cloud Stream 함수형
  소비자, 리액티브 소비자.
- Spring `@Scheduled`와 Quartz 이외의 스케줄 진입점: `TaskScheduler.schedule(Runnable)` 직접 호출,
  `ScheduledExecutorService`, 리액티브·코루틴 `@Scheduled`.
- 스케줄 실행 안에서 다른 스레드·다른 서비스로 넘어간 작업의 귀속.
- 틱 한 번이 여러 테스트의 데이터를 함께 처리한 경우를 테스트별로 나누는 것(원리상 불가, §7).

## 3. 요구사항

| ID | 요구사항 | 검증 |
|---|---|---|
| BSA-REQ-001 | `testKeyHeader`가 켜져 있으면 Spring Kafka 배치 리스너(`BatchMessageListener` 계열 4종, `List`/`ConsumerRecords` 인자)와 Spring AMQP 배치 리스너(`onMessageBatch(List<Message>[, Channel])`)를 위빙한다 | `MessagingWeaveIT` |
| BSA-REQ-002 | 배치의 헤더 보유 레코드가 모두 같은 키를 가리키고 그 키가 등록돼 있으면, 리스너 호출 동안 그 테스트 store를 고정(pinned)한다. 호출 뒤 이전 컨텍스트로 되돌린다 | `MessagingBatchAdviceTest`, 포크 E2E |
| BSA-REQ-003 | 배치에 서로 다른 키가 2개 이상이고 그중 하나라도 등록돼 있으면, 호출 동안 임시 store에 기록하고 호출이 끝날 때 등록된 각 테스트 store에 OR 병합한다(공유 귀속). 해당 테스트 사이드카에 `sharedBatches`를 기록하고 `mixedBatches` 메트릭을 올린다. 미등록 키의 레코드 처리분도 등록된 테스트에 함께 붙는다(계약으로 명시, D1) | `MessagingBatchAdviceTest`, 포크 E2E |
| BSA-REQ-004 | 헤더가 하나도 없는 배치는 소비 스레드의 컨텍스트를 그대로 둔다. 헤더는 있으나 등록된 키가 하나도 없으면 차단(blocked)한다. **안전하지 않은 키가 하나라도 있으면 호출 전체를 차단**하고 `unsafeTestKeys`를 올린다 | `MessagingBatchAdviceTest` |
| BSA-REQ-005 | 공유 귀속 중에 대상 테스트가 stop되면, stop 시점까지 임시 store에 쌓인 probe를 그 테스트에 병합한 뒤 flush한다. 같은 배치가 한 테스트에 두 번 집계되지 않는다 | `MessagingBatchAdviceTest` |
| BSA-REQ-006 | 공유 귀속이 진행 중인 스레드에서 중첩 호출된 배치 리스너(필터링 어댑터 → 실제 어댑터)는 아무것도 바꾸지 않는다(바깥 호출이 결정) | `MessagingBatchAdviceTest` |
| BSA-REQ-010 | `scheduleCapture=true`일 때 Spring `ScheduledMethodRunnable.run()`과 Quartz `Job.execute(JobExecutionContext)`(추상 상위 클래스가 선언한 것 포함)를 위빙한다. 기본값 false에서는 아무것도 위빙하지 않는다 | `ScheduleWeaveIT` |
| BSA-REQ-011 | 스케줄 실행에 진입할 때 스레드에 컨텍스트가 없거나, 있더라도 트레이서 scope가 만든 store(`keySource`가 정확히 `trace`)이면 실행 전용 store를 만들어 고정하고, 끝나면 되돌린다. 고정·차단 상태이거나 그 밖의 컨텍스트(제어 평면·헤더·baggage·요청 진입)가 있으면 아무것도 하지 않는다 | `ScheduledRunRecorderTest`, `ScheduleWeaveIT` |
| BSA-REQ-012 | 실행 전용 store는 레지스트리 밖에 둔다. 넘겨받은 trace store가 비어 있으면 레지스트리에서 버린다. 스케줄 캡처가 `DropAttributor`의 활성 테스트 수·`maxStores`·reaper 부담을 늘리지 않는다 | `ScheduledRunRecorderTest` |
| BSA-REQ-013 | 실행이 끝나면 커버리지 모양(클래스별 probe 비트의 해시)을 계산한다. 처음 보는 모양이면 `_scheduled/<job>-<shape>.exec`를 쓴다(임시 파일 → 원자적 이동). 쓰기에 실패한 모양은 다음 주기 flush와 종료 때 다시 시도한다 | `ScheduledRunRecorderTest` |
| BSA-REQ-014 | 실행 구간을 색인에 남긴다. 같은 잡·같은 모양이고 두 구간이 `scheduleCoalesceGapMillis` 이내로 붙어 있으면 한 구간으로 잇는다(시작은 min, 끝은 max). 색인은 메모리(최근 65,536구간)와 `_scheduled/runs-<jvm>-<seq>.tsv`에 둔다 | `ScheduledRunRecorderTest` |
| BSA-REQ-015 | 모양 수가 JVM당 상한(1,024)을 넘으면 새 모양은 JVM당 하나인 overflow 모양(`overflow-<jvm>`)에 합친다(과귀속 방향). `scheduledShapeOverflow` 메트릭을 올린다 | `ScheduledRunRecorderTest` |
| BSA-REQ-016 | 실행의 종료 처리와 테스트 stop의 병합이 겹쳐도 그 실행은 "실행 중"이나 "색인" 중 정확히 한 곳에서 보인다(빠지지도 두 번 기록되지도 않는다) | `ScheduledRunRecorderTest` |
| BSA-REQ-017 | 색인 파일은 세그먼트로 돌린다(세그먼트당 125,000줄, 최근 8개 유지). 지워진 범위는 새 세그먼트 첫 줄 `#dropped-before`로 남긴다 | `ScheduledRunRecorderTest` |
| BSA-REQ-020 | 테스트 종료 경로(제어 평면 stop, `CoverageControl.deactivate`, 종료 훅의 부분 덤프)에서, 스케줄 귀속 대상 테스트는 `[store 시작, 지금]`과 겹치는 스케줄 구간의 모양을 store에 OR 병합한 뒤 flush한다. 실행 중인 스케줄 실행은 현재 스냅샷을 병합한다 | `ScheduledAttributionTest`, 포크 E2E |
| BSA-REQ-021 | 귀속 대상: 기본(`scheduleAttribution=optin`)은 스스로 표시한 테스트만이다(`start?scheduled=true`, `CoverageControl.claimScheduled(testId)`, 테스트킷 `@CoversScheduled`). `scheduleAttribution=all`이면 명시적으로 stop된 모든 테스트가 대상이다. 종료 훅의 부분 덤프에서는 표시한 테스트와 제어 평면으로 시작한 테스트만 대상이다(traceId store 제외) | `ScheduledAttributionTest`, `ControlEndpointTest` |
| BSA-REQ-022 | 스케줄 커버리지를 받은 테스트의 사이드카에 `scheduledRuns`(병합한 구간 수 + probe가 있는 실행 중 실행 수), `scheduledShapes`(병합한 구간의 서로 다른 모양 수), 색인이 잘린 경우 `scheduledRunsTruncated=true`를 기록한다. 0이면 필드를 쓰지 않는다 | `ScheduledAttributionTest` |
| BSA-REQ-030 | `TraceMergeMain`에 `--test-windows <파일 또는 디렉터리>`와 `--schedule-slack-ms <ms>`(기본 0)를 추가한다. 서비스 디렉터리의 `_scheduled/` 색인을 읽어, 각 테스트 구간과 겹치는 모양 exec를 그 서비스의 `<testId>.exec`에 병합한다. 옵션이 없으면 지금과 같다 | `TraceMergeMainTest`, `ScheduledWindowMergerTest` |
| BSA-REQ-031 | 리포트 시점 병합은 `testId`와 색인의 exec 이름을 `TestKeys.isSafeExternalKey`로 검사한다. 위반한 줄은 건너뛰고 개수를 경고한다 | `ScheduledWindowMergerTest` |
| BSA-REQ-032 | 테스트킷은 `-Dpjacoco.test-windows=<디렉터리>`가 있으면 스케줄 귀속 대상 테스트의 `시작<TAB>끝<TAB>testId`를 JVM별 파일 `windows-<jvm>.tsv`에 덧붙인다. 제어 URL이 없어도 동작한다 | `PjacocoWindowsTest` |
| BSA-REQ-040 | 새 기능을 모두 끈 기본 설정에서 기존 테스트 전부가 그대로 통과한다. `HotPathGuardTest` 해시는 바뀌지 않는다 | 전체 회귀 |
| BSA-REQ-041 | 새 advice와 recorder는 어떤 경우에도 애플리케이션 스레드로 예외를 던지지 않는다. 위빙 실패는 경고 후 계속한다 | `ScheduleWeaveIT`, 단위 테스트 |
| BSA-REQ-042 | 구버전 에이전트에 `claimScheduled`가 없어도 테스트킷의 인-프로세스 활성화(`isReady`/`activate`/`deactivate`)는 그대로 동작한다 | `InProcessBridgeTest` |

## 4. 설계

### 4.1 공통 기반: `TestStore`의 병합과 진행 중 출처

`TestStore`에 비-핫패스 메서드를 추가한다. `record()`는 바꾸지 않는다.

```java
public void mergeFrom(Map<Long, ClassProbes> snapshot)   // classId별 OR
public void attachLiveSource(TestStore source)           // 공유 귀속 진행 중인 임시 store 등록
public boolean detachLiveSource(TestStore source)        // 아직 붙어 있었으면 true
public void absorbLiveSources()                          // 테스트 종료 시: 붙어 있는 것을 모두 병합하고 닫음
```

- `mergeFrom`: 같은 classId는 길이가 같은 probe 배열끼리 OR한다. 길이가 다르면(클래스 재정의) 건너뛴다.
  없으면 복사해 넣는다. `firstProbeAtMillis`가 0이면 채우고 `writes`를 올린다.
- 진행 중 출처는 store 안의 작은 락으로 보호한다. `absorbLiveSources`는 붙어 있는 임시 store의 현재
  스냅샷을 병합하고 `sharedBatches`를 올린 뒤 목록을 비우고 닫힘으로 표시한다. 닫힌 뒤의
  `detachLiveSource`는 false를 돌려주므로 같은 배치가 두 번 집계되지 않는다(BSA-REQ-005).
- 레지스트리는 테스트 종료 경로(`closeForStop`, `stopUnlessEmpty`, `dumpRemainingAsPartial`)에서 빈 store
  판정 **전에** 한 곳(`closing(store, explicitStop)`)을 거친다. 여기서 `absorbLiveSources`와 4.4.1의
  스케줄 병합을 호출한다. idle flush와 cap 축출은 거치지 않는다.

### 4.2 배치 리스너 (G1)

**위빙.** `MessagingInboundActivator`에 배치용 매처를 추가한다.

| 타입 | 메서드 | 첫 인자 |
|---|---|---|
| `org.springframework.kafka.listener.BatchMessageListener` 계열 (`GenericMessageListener` 상속) | `onMessage` | `java.util.List` 또는 `org.apache.kafka.clients.consumer.ConsumerRecords` |
| `org.springframework.amqp.core.BatchMessageListener` | `onMessageBatch` | `java.util.List` |
| `org.springframework.amqp.rabbit.listener.api.ChannelAwareBatchMessageListener` | `onMessageBatch` | `java.util.List` |

`@KafkaListener` 배치는 `BatchMessagingMessageListenerAdapter`를 거치므로 어댑터가 잡힌다. 브리지·합성
메서드와 JDK·JaCoCo·ASM·에이전트 타입은 기존 규칙대로 제외한다. 첫 인자가 `List`인 `onMessage`는
Kafka `GenericMessageListener` 하위 타입에서만 잡는다. 레코드 매처(첫 인자 `ConsumerRecord`/`Message`)와
배치 매처는 첫 인자 타입으로 배타적이다.

**결정 로직.** `MessagingAdvice.activateBatch(Object batch)`:

1. 이 스레드에서 공유 귀속이 이미 진행 중이면 `null`(아무것도 바꾸지 않음, BSA-REQ-006).
2. `batch`를 `Iterable`로 돌며 각 원소에서 기존 `readHeader`로 키를 읽어, 순서를 지킨 중복 없는 키
   집합을 만든다. `Iterable`이 아니거나 키가 0개면 `null`.
3. 안전하지 않은 키가 하나라도 있으면 키마다 `unsafeTestKeys`를 올리고 `setBlocked()`.
4. 각 키를 `registry.active(key, "header")`로 store에 대응시킨다(strict에서 미등록이면 null).
5. 대응된 store가 0개면 `setBlocked()`.
6. 서로 다른 키가 1개면 `setPinned(store)`.
7. 서로 다른 키가 2개 이상이면 레지스트리 밖 임시 `TestStore`를 만들어 `setPinned`하고, 대응된 각
   store에 `attachLiveSource(임시)`한다. `mixedBatches`를 올리고 스레드에 진행 중 표시를 한다.

종료(`deactivateBatch`)는 예외 여부와 무관하게: 임시 store가 있으면 스냅샷을 떠서 각 대상에
`detachLiveSource`가 true일 때만 `mergeFrom` + `sharedBatches` 증가, 진행 중 표시 해제, 이전 컨텍스트 복원.

**3번(안전하지 않은 키 → 전체 차단)의 이유.** 기존 계약은 "거부된 외부 키의 커버리지는 다른 exec로 새지
않는다"이다. 경로 문자나 제어문자가 든 키는 정상 테스트 러너가 만들지 않는 입력이므로, 그 배치를 등록된
테스트에 붙이지 않는다.

**7번(공유 귀속)의 이유와 범위.** 병렬 실행에서는 한 poll에 여러 테스트의 레코드가 섞이는 것이 보통이다.
섞인 배치를 버리면 배치가 우연히 한 테스트 것일 때만 귀속돼 exec가 실행마다 달라진다. 공유 귀속은 각
테스트가 자기 레코드 처리분을 항상 받는다. 대가는 정밀도다: 같은 배치의 다른 레코드(다른 테스트, 이미
끝나 미등록이 된 테스트) 처리분이 함께 붙는다. 미등록 키가 섞였다고 배치 전체를 막으면, 먼저 끝난
테스트의 남은 메시지 때문에 다른 테스트의 귀속이 실행마다 달라지므로 막지 않는다. `sharedBatches`로
드러낸다. → **결정 D1**

### 4.3 스케줄 캡처 (G2)

새 패키지 `io.pjacoco.agent.schedule`.

**위빙 (`ScheduleInboundActivator`, `scheduleCapture=true`일 때만).**

| 대상 타입 | 메서드 | 잡 이름 |
|---|---|---|
| `org.springframework.scheduling.support.ScheduledMethodRunnable` | `run()` (무인자) | `getMethod()`의 `<선언 클래스>#<메서드>`. 못 읽으면 `getTarget()`의 클래스 이름, 그것도 없으면 `unknown` |
| `org.quartz.Job`의 하위 타입 중 `execute`를 선언한 클래스(인터페이스·합성 제외, **추상 포함**) | `execute(JobExecutionContext)` (추상·브리지 제외) | `quartz-<JobDetail 키>`, 못 읽으면 실행 객체의 클래스 이름 |

- 타입 매처는 기존 메시징 매처와 같은 틀이다: 인터페이스·합성·JDK·에이전트·JaCoCo·ASM 제외 +
  `declaresMethod(named("execute"))` + `failSafe(hasSuperType(named("org.quartz.Job")))`. 추상 클래스를
  빼지 않는다. `QuartzJobBean`은 추상 클래스이고 `execute`를 `final`로 선언하므로, 빼면 그 하위 잡이
  하나도 잡히지 않는다.
- advice는 `ScheduleAdvice.Spring`과 `ScheduleAdvice.Quartz` 두 내부 클래스로 나눈다(ByteBuddy는 advice
  클래스당 진입·종료 한 쌍이다).
- 잡 이름은 리플렉션으로 읽는다(에이전트는 Spring·Quartz에 의존하지 않는다).

**잡 이름 → 파일 stem (`ScheduleNames`).**

1. CGLIB 접미사(`$$SpringCGLIB$$…`, `$$EnhancerBySpringCGLIB$$…` 등)를 뗀다.
2. `[A-Za-z0-9._$#-]` 밖의 문자와, 다른 `.` 바로 뒤의 `.`, 맨 앞의 `.`을 `_`로 바꾼다.
3. 앞 80자 + `-` + 원래 이름(UTF-8)의 SHA-1 앞 8자리.

손실 변환(치환·절단)으로 서로 다른 잡이 같은 stem이 되지 않게 원래 이름의 해시를 붙인다. exec 이름은
`<stem>-<shape 12자리>`이고 최대 102바이트다.

**실행 수명주기 (`ScheduledRunRecorder`).**

```
begin(jobName):
  닫혔거나 pinned면 → null
  prev = CoverageContext.get()
  prev가 있고 prev.keySource()가 "trace"가 아니면 → null     // 테스트·요청의 컨텍스트는 그대로 둔다
  prev가 있고 비어 있으면 → registry.discardIfEmpty(prev), prev = null   // BSA-REQ-012
  store = new TestStore(jobStem, now, null)                   // 레지스트리 밖
  락 안에서 inFlight에 등록, CoverageContext.setPinned(store)
  return Run(jobStem, store, startMillis, prev)

end(run):
  CoverageContext.restore(run.prev, false)
  snapshot = store.snapshot()                                 // 이 스레드만 쓰므로 여기서 확정
  shape = sha1(정렬된 classId + probe 비트)[0..12)             // 비어 있으면 생략
  락 안에서:
    inFlight.remove(run)이 false면 → return                    // close()가 이미 처리
    비어 있지 않으면: 모양 등록(4.3.2) + 구간 게시(4.3.1)
  락 밖에서: 저장 안 된 모양 exec 쓰기

close():                                                      // 종료 훅
  락 안에서: 닫힘 표시, inFlight의 각 실행을 현재 스냅샷·현재 시각으로 게시하고 비움
  락 밖에서: 저장 안 된 모양 exec 쓰기, 색인 flush
```

- **원자성 (BSA-REQ-016):** `begin`·`end`·`close`·`mergeInto`(4.4.1)는 recorder 락 하나를 쓴다. `end`는
  "inFlight 제거 + 구간 게시"를 한 임계 구역에서 한다. 스냅샷과 해시는 락 밖에서 먼저 만들므로, 그 사이의
  `mergeInto`는 이 실행을 inFlight에서 온전한 스냅샷으로 본다. 디스크 쓰기는 락 밖이다.
- **트레이서 scope를 넘겨받는 이유:** OTel javaagent의 스케줄링 계측은 `ScheduledMethodRunnable.run()`
  바깥에서 새 root span의 scope를 연다. 그러면 진입 시점에 이미 `TraceScopeBridge.enter`가 만든 traceId
  store가 컨텍스트에 있다. 이 store는 `keySource`가 `trace` 하나뿐이다(요청 스레드의 store는
  `ServletAdvice`가 `otel`·`brave`·`baggage`·`header`를, 테스트 스레드의 store는 `control`을 남긴다).
- **빈 trace store를 버리는 이유:** 넘겨받은 traceId store를 레지스트리에 두면 실행마다 빈 store가 40초
  (idle 30초 + 유예 10초)씩 남는다. 100ms 주기 잡이면 400개가 쌓여 `maxStores`(1,000)와 활성 테스트 수를
  잠식하고 빈 exec를 틱마다 만든다. 진입 시점에는 그 store를 다른 스레드가 쓰고 있을 수 없으므로(scope를
  연 직후이고 앱 코드가 아직 돌지 않았다) 비어 있으면 레지스트리에서 뺀다. 실행 중에 다른 스레드가 같은
  trace로 scope를 열면 레지스트리가 새 store를 만든다. 진입 시점에 이미 probe가 있으면(예: `includes=*`로
  Spring 래퍼까지 계측) 버리지 않고 두며, 그 store는 지금처럼 매핑 안 된 trace exec가 된다.
- **고정(pinned)하는 이유:** Spring 6.1+의 observation과 Sleuth는 `run()` 안에서 새 trace scope를 연다.
  고정하지 않으면 `TraceScopeBridge.enter`가 컨텍스트를 traceId store로 바꾼다. 고정하면 트레이서 유무와
  관계없이 `_scheduled/`로 모인다.

#### 4.3.1 구간 색인

구간 = `(startMillis, endMillis, execStem)`.

- **잇기:** 같은 잡의 직전 구간과 모양이 같고 두 구간이 `scheduleCoalesceGapMillis`(기본 1000) 이내로
  붙어 있으면(`새 시작 ≤ 직전 끝 + gap` 이고 `새 끝 ≥ 직전 시작 − gap`) 직전 구간을
  `시작 = min, 끝 = max`로 넓힌다. 같은 잡의 겹친 실행이 순서가 바뀌어 끝나도 범위를 잃지 않는다.
- **잇기의 오차:** 두 실행 사이의 빈 시간에 완전히 들어가는 테스트도 그 모양을 받는다. 오차는 gap 이하의
  시간이고, 붙는 것은 바로 앞뒤에 실행된 같은 모양이다.
- **메모리:** 삽입 순서를 지키는 집합에 최근 65,536구간을 둔다. 넓어진 구간은 꼬리로 옮긴다(계속 이어지는
  구간이 가장 오래된 칸에 머물다 밀려나지 않게). 밀려난 구간은 잡별 "직전 구간" 표에서도 지우고
  `truncatedBefore = max(truncatedBefore, 밀려난 구간의 끝)`으로 기억한다. 테스트 시작 시각이
  `truncatedBefore` 이하면 잘린 것으로 본다.
- **파일:** `runs-<jvm>-<seq>.tsv`, 한 줄에 `start<TAB>end<TAB>execStem`. `<jvm>`은 `DropAttributor`의
  JVM 토큰(`<pid>-<nonce>`)과 같은 방식이다. 덧붙이기만 한다. 넓어진 구간은 새 값의 줄이 다시 쓰인다.
  읽는 쪽은 "어느 줄이든 겹치면 그 모양을 포함"으로 해석하므로 중복 줄은 무해하다.
- **쓰는 시점:** 1초 주기 데몬 스레드(`pjacoco-sched-flush`)와 `close()`. 제어 평면 stop에서는 쓰지 않는다
  (에이전트 안 귀속은 메모리 색인을 쓰고, 리포트 시점 귀속은 drain 대기 뒤에 읽는다).
- **세그먼트 (BSA-REQ-017):** 세그먼트가 125,000줄에 이르면 `<seq>`를 올려 새 파일을 연다. 9번째 세그먼트를
  열 때 가장 오래된 것을 지우고, 지운 줄들의 최대 끝 시각을 새 세그먼트 첫 줄
  `#dropped-before<TAB><millis>`로 남긴다. 디스크의 색인은 JVM당 최대 1,000,000줄이다.

#### 4.3.2 모양

- 모양 = 스냅샷의 `(classId 오름차순, probe 비트)`에 대한 SHA-1 앞 12자리. 키는 `<jobStem>-<shape>`.
- recorder 락 아래의 맵에 `키 → (불변 스냅샷, 저장 여부)`로 둔다. 처음 보는 키만 등록한다.
- **상한과 overflow (BSA-REQ-015):** 등록된 모양이 1,024개면 새 모양은 등록하지 않고 JVM당 하나인 overflow
  누적기에 OR한다(copy-on-write: 새 맵을 만들어 참조를 바꾼다). 그 실행의 구간은 `overflow-<jvm>`를
  가리킨다. overflow 파일은 변경이 있을 때 주기 flush에서 다시 쓴다. 파일 이름에 JVM 토큰이 들어가므로
  출력 디렉터리를 같이 쓰는 다른 JVM과 겹치지 않는다. 잡 수와 무관하게 overflow는 JVM당 파일 하나다.
- **저장 실패 복구 (BSA-REQ-013):** "관측한 모양"과 "저장에 성공한 모양"을 구분한다. 저장 안 된 모양은
  매 `end` 뒤, 주기 flush, `close()`에서 다시 쓴다. 끝내 실패하면 종료 때 경고한다.
- **모양 exec의 내용:** 세션 id는 exec 이름, 시각은 그 모양을 처음 본 실행의 시작·끝이다. 같은 내용의
  파일을 여러 JVM이 써도 원자적 이동이라 결과가 같다. 사이드카 JSON은 쓰지 않는다.

### 4.4 스케줄 귀속 (G3)

**겹침 규칙.** 구간 `[s, e]`와 테스트 구간 `[ts, te]`가 `s ≤ te && e ≥ ts`면 겹친다.

#### 4.4.1 에이전트 안에서 (제어 평면 · 인-프로세스)

에이전트가 테스트의 시작·끝과 스케줄 구간을 같은 시계로 안다.

- **대상 표시:** `TestStore.claimsScheduled` 플래그.
  - `POST /__coverage__/test/start?testId=..&scheduled=true`
  - `CoverageControl.claimScheduled(String testId)` — 추가 메서드다. `activate` 뒤에 부른다. 기존
    `activate`/`deactivate` 서명은 그대로다.
- **연결:** 레지스트리는 널 가능한 `ScheduleAttribution` 인터페이스 하나만 안다.
  ```java
  void onTestClosing(TestStore store, long nowMillis, boolean explicitStop)
  ```
  4.1의 `closing(store, explicitStop)`이 호출한다. `closeForStop`과 `stopUnlessEmpty`는
  `explicitStop=true`, `dumpRemainingAsPartial`은 `false`다.
- **대상 판정 (BSA-REQ-021):** `store.claimsScheduled()`이면 대상이다. `scheduleAttribution=all`이면
  `explicitStop`이거나 `keySource`에 `control`이 있는 store도 대상이다. 종료 훅에서 남은 traceId store는
  표시하지 않은 한 대상이 아니다.
- **병합:** recorder 락 안에서 `[store.startedAtMillis(), now]`와 겹치는 구간의 모양과, 실행 중인 실행의
  현재 스냅샷을 `store.mergeFrom`한다. 결과(구간 수, 모양 수, 잘림)를 store에 남겨 사이드카에 쓴다.
- trace 모드의 idle flush와 cap 축출에서는 병합하지 않는다. 그 store는 traceId이고 테스트 구간을
  에이전트가 모른다. 이 경우는 4.4.2로 처리한다.

#### 4.4.2 리포트 시점 (trace 모드 · 분산)

`TraceMergeMain`에 옵션을 추가한다.

```
--test-windows <파일 또는 디렉터리>   # 줄마다: startMillis<TAB>endMillis<TAB>testId. 디렉터리면 그 안의 *.tsv 전부
--schedule-slack-ms <ms>             # 테스트 구간을 앞뒤로 넓힌다. 기본 0
```

- 기존 병합이 끝난 뒤, `TraceMergeMain`이 서비스 디렉터리마다 `ScheduledWindowMerger`를 부른다
  (`DistributedCollector`·`DistributedCoverageMerger`·`TraceCoverageMerger`는 고치지 않는다).
- `_scheduled/runs-*.tsv`를 모두 읽고, 각 테스트 구간과 겹치는 줄의 exec를 리포트의
  `<service>/<testId>.exec`에 OR 병합한다. 파일이 없으면 만든다. 리포트 디렉터리가 없으면 만든다
  (`_scheduled/`만 있는 서비스는 기존 병합이 디렉터리를 만들지 않는다).
- **경로 안전 (BSA-REQ-031):** `testId`(`TestIdNormalizer.normalize` 뒤)와 색인의 exec 이름은
  `TestKeys.isSafeExternalKey`를 통과해야 한다. 위반한 줄은 건너뛰고 개수를 경고한다.
- **오류 처리:** `--test-windows` 경로가 없으면 종료 코드 1. `--schedule-slack-ms`가 숫자가 아니거나
  음수면 2. 색인이 가리키는 exec가 없거나 손상됐으면 경고 후 계속한다. 형식이 틀린 줄은 건너뛰고 개수를
  경고한다.
- **색인 잘림:** `#dropped-before` 시각 이하에서 시작하는 테스트 구간이 있으면 그 수를 경고한다.
- **시계:** 구간 시각은 러너 시계, 색인 시각은 SUT 시계다. 호스트가 다르면 `--schedule-slack-ms`로 보정한다.

#### 4.4.3 테스트킷

- `testkit-core`
  - `Pjacoco.start(testId, shardId, boolean scheduled)`: 기존 2인자는 `false`로 위임한다. `scheduled`면
    요청에 `&scheduled=true`를 붙이고 `ConcurrentHashMap<String, Long>`에 시작 시각을 넣는다(testId는
    invocation마다 고유하다).
  - `Pjacoco.stop`: 맵에서 항상 꺼낸다. 꺼낸 값이 있고 `-Dpjacoco.test-windows=<디렉터리>`가 있으면
    `windows-<pid>-<nonce>.tsv`에 한 줄을 덧붙인다(디렉터리 생성, 정적 락, 줄 하나를 한 번의 write로).
    JVM마다 파일이 달라 포크된 테스트 JVM끼리 겹치지 않는다. 탭·개행이 든 testId는 쓰지 않는다. 실패는
    삼킨다.
  - 창 기록은 `Pjacoco.enabled()`(제어 URL 유무)와 무관하다. 제어 평면 없이 trace 모드로 도는 테스트도
    창을 남긴다.
  - `InProcessBridge.claimScheduled(testId)`: 메서드 조회를 **별도의 try/catch**로 한다. 구버전
    에이전트에서 조회가 실패해도 `isReady`/`activate`/`deactivate` 핸들은 살아 있다(BSA-REQ-042).
- `testkit-junit5`
  - `@CoversScheduled`(클래스·메서드). 메서드 → 클래스 순으로 찾는다.
  - `PjacocoExtension`: 표시가 있으면 `start(…, true)`.
  - `PjacocoInProcessExtension`: `activate` 뒤에 `claimScheduled`. 인-프로세스 경로는 에이전트 안 귀속을
    쓰므로 창 파일을 쓰지 않는다.
- JUnit 4는 코어 API를 직접 부르거나 `scheduleAttribution=all`을 쓴다.

### 4.5 옵션 · 메트릭 · 출력

**에이전트 옵션 (`KNOWN_KEYS` 26 → 29).**

| 옵션 | 기본값 | 의미 |
|---|---|---|
| `scheduleCapture` | `false` | 스케줄 진입점 위빙과 `_scheduled/` 기록 |
| `scheduleAttribution` | `optin` | `optin`: 표시한 테스트만 병합. `all`: 명시적으로 stop된 모든 테스트에 병합 |
| `scheduleCoalesceGapMillis` | `1000` | 같은 잡·같은 모양의 구간을 잇는 최대 간격 |

- 잘못된 값(`scheduleAttribution`이 `optin`·`all`이 아님, gap이 숫자가 아니거나 음수)은 `parse()`에서 바로
  경고를 남기고 기본값을 쓴다(시작 로그에 보인다).
- 배치 리스너는 새 옵션 없이 `testKeyHeader`를 따른다.
- Gradle·Maven 플러그인에는 넣지 않는다. 두 플러그인은 지금도 기본 옵션(`destfile`, `port`, `includes`,
  `excludes`, `aggregate`, `junit4Auto`)만 다루고 `testKeyHeader`·`traceKeyAutoCreate`·`unattributedExec`는
  `-javaagent` 인자로 직접 준다.

**메트릭 (`Metrics.summary` 끝에 덧붙임, 기존 키 이름·순서 유지).**
`mixedBatches`, `scheduledRuns`, `scheduledShapes`, `scheduledShapeOverflow`, `scheduledRunsMerged`.

**출력 구조.**

```
<destfile>/
  <testId>.exec / <testId>.json        # 사이드카에 sharedBatches·scheduledRuns·scheduledShapes·
                                       # scheduledRunsTruncated (있을 때만)
  _scheduled/
    <job>-<shape>.exec                 # 모양당 하나
    overflow-<jvm>.exec                # 모양 상한을 넘었을 때만
    runs-<jvm>-<seq>.tsv               # 구간 색인 세그먼트
  _diagnostics/ ...                    # 기존
```

### 4.6 스레드 안전 · 실패 격리 · 종료 순서

- recorder 락은 실행의 시작·끝과 테스트 종료 때만 잡는다. probe 경로에서는 잡지 않는다.
- advice 진입·종료는 `suppress = Throwable.class`이고, recorder의 공개 메서드는 모든 `Throwable`을
  삼키고 `swallowedExceptions`를 올린다.
- 파일 쓰기 실패는 경고 후 메모리 색인만으로 계속한다(에이전트 안 귀속은 그대로 동작).
- **종료 훅 순서:** reaper 정지 → `pjacoco-sched-flush` 정지(`shutdown` 후 2초 대기, 진행 중인 쓰기를 끊지
  않는다) → `dumpRemainingAsPartial`(실행 중 실행의 스냅샷을 병합하려면 recorder가 살아 있어야 한다) →
  `recorder.close()` → 진단 exec → aggregate → 제어 엔드포인트 정지 → trace-map → summary.
- `close()` 뒤의 `begin`은 null을 돌려주고, 늦게 도착한 stop의 병합은 메모리 색인으로 그대로 동작한다.

## 5. 결정이 필요한 항목

| # | 질문 | 이 문서의 선택 | 대안 |
|---|---|---|---|
| D1 | 키가 섞인 배치 | 등록된 모든 테스트에 공유 귀속. 안전하지 않은 키가 있으면 전체 차단 | 아무에게도 주지 않고 `_ambiguous` (정밀하나 병렬에서 실행마다 결과가 달라짐) |
| D2 | 시간 구간이 겹치는 스케줄 테스트가 둘 | 둘 다에 병합 (과선택 있음, 누락 없음). 정밀도가 필요하면 `@ResourceLock`으로 스케줄 테스트끼리 직렬화 | 겹치면 병합하지 않음 |
| D3 | 스케줄 exec의 단위 | 모양당 파일 하나 + 구간 색인 | 실행당 파일 하나 (단순하나 파일 수 = 실행 시간/주기) |
| D4 | 귀속 대상 기본값 | 표시한 테스트만 (`optin`) | 모든 테스트 (`all`): 누락은 없으나 짧은 주기 잡의 빈 틱이 모든 테스트에 붙음 |
| D5 | AMQP 배치 리스너 포함 여부 | 포함 (같은 advice, 매처 2줄) | Kafka만 하고 후속으로 미룸 |

## 6. 대안 검토

- **활성 테스트가 1개일 때 컨텍스트 없는 probe를 그 테스트에 직접 기록** (`DropAttributor` n==1 분기
  변경): 기각. trace 모드에서는 traceId store가 idle 30초 + 유예 10초 동안 활성으로 남아 n==1이 거의
  성립하지 않는다(실측: 테스트가 하나인데 `_ambiguous`로 감). 다른 테스트를 전부 멈춰야 하고, 스케줄과
  무관한 배경 스레드의 코드까지 붙는다.
- **트레이서가 만든 `<traceId>.exec`를 그대로 스케줄 실행 exec로 사용:** 기각. 트레이서와 버전에 따라
  스케줄 실행에 trace가 있을 수도 없을 수도 있다. 파일 수가 실행 수에 비례한다. 스케줄 실행과 다른 고아
  trace를 구분할 수 없다.
- **핫패스에서 여러 store로 동시 기록(fan-out store):** 기각. `TestStore.record`에 분기가 추가된다.
  호출이 끝날 때 병합하는 방식으로 같은 결과를 얻는다.
- **trace store가 비어 있을 때만 넘겨받기:** 기각. 기본값 `includes=*`에서는 Spring의 실행 래퍼가 먼저
  probe를 남겨, OTel + Spring 조합에서 넘겨받기가 일어나지 않는다. 이 조건이 막으려던 경우(테스트의
  trace가 흐르는 소비자 스레드가 `Job.execute`를 직접 부름)는 7장의 한계로 둔다.

## 7. 한계

- **일괄 처리 잡:** 틱 한 번이 테스트 A와 B의 데이터를 함께 처리하면 그 실행은 나눌 수 없다. 구간이
  겹치는 스케줄 테스트 모두에 붙는다.
- **빈 틱:** 할 일이 없는 틱의 커버리지도 구간이 겹치면 붙는다. `optin` 기본값으로 범위를 스케줄 테스트로
  좁힌다.
- **오래 도는 실행:** 실행이 끝나야 모양이 확정된다. 에이전트 안 귀속은 실행 중 스냅샷을 병합하지만,
  리포트 시점 귀속은 끝나지 않은 실행을 종료 훅에서만 본다.
- **실행이 넘긴 작업:** 스케줄 실행이 executor·메시지·HTTP로 넘긴 작업은 스케줄 store로 가지 않는다.
- **테스트 구간 이후의 실행:** 테스트는 스케줄 실행이 일어날 때까지 스스로 기다려야 한다(Awaitility 등).
  stop 이후에 시작된 실행은 그 테스트에 붙지 않는다.
- **trace가 흐르는 스레드의 직접 호출:** 서블릿이 아닌 진입점(메시지 소비자, WebFlux, gRPC)에서 테스트의
  trace가 흐르는 스레드가 `ScheduledMethodRunnable.run()`이나 `Job.execute(ctx)`를 직접 부르면, 그
  store도 `keySource`가 `trace`뿐이라 스케줄 실행으로 넘겨받는다. 그 부분은 테스트의 trace exec가 아니라
  `_scheduled/`로 간다. 넘겨받을 때 그 trace store가 비어 있었으면 레지스트리에서 빠지므로, 실행이 끝난 뒤 같은
  scope에서 이어지는 코드는 컨텍스트 없이 돌아 드롭으로 집계된다.
- **공유 귀속 중 stop:** 섞인 배치를 처리하는 도중 stop된 테스트는 stop 시점까지의 probe만 받는다.
- **중첩 배치 어댑터:** 필터링 어댑터가 일부 레코드를 걸러도 바깥 호출이 본 키 전체에 귀속한다.
- **색인 보존:** 메모리 색인은 최근 65,536구간, 디스크 색인은 JVM당 최근 1,000,000줄이다. 그보다 오래된
  범위에 걸친 테스트는 `scheduledRunsTruncated`(에이전트 안) 또는 병합기 경고(리포트 시점)로 드러난다.
- **기존 경로의 미검증 testId:** `TraceCoverageMerger`는 trace-map의 testId를 검사 없이 파일 이름으로
  쓴다(이 사이클 이전부터). 이번에는 새 병합기만 검사한다.
- **검증 범위:** 10장에 실제 앱으로 확인한 조합이 있다. 확인하지 않은 것: Spring Framework 6.2,
  Quartz와 Spring 6.1의 조합, 실제 브로커를 거친 배치 리스너.
- **Quartz 잡의 생성·주입:** Quartz는 `execute`를 부르기 전에 잡 객체를 만들고 속성을 주입한다. 잡 클래스의
  생성자와 setter는 스케줄 실행으로 잡히지 않고 컨텍스트 없이 돈다.
- **실제 샘플에서 본 대상 밖 진입점:** `ThreadPoolTaskScheduler`에 `Runnable`을 직접 등록하는 상주 데몬
  (TERASOLUNA 비동기 배치 데몬 방식), `java.util.Timer`의 `TimerTask`. 둘 다 2장의 비목표에 해당하며 지금은
  잡히지 않는다.
- **다른 위빙의 같은 위험:** 10장의 결함(다른 에이전트가 런타임 생성 인터페이스를 덧붙인 클래스의 변환
  실패)은 이번에 스케줄 위빙에서만 고쳤다. 메시징·서블릿 등 기존 위빙은 Byte Buddy 기본 설정 그대로다.
  리스너 클래스가 `Runnable`·`Callable`이기도 하면 OTel과 함께 쓸 때 같은 실패가 날 수 있다.

## 8. 테스트 전략

| 층 | 대상 | 방법 |
|---|---|---|
| 단위 (`agent/src/test`) | `TestStore` 병합·진행 중 출처, `MessagingAdvice.activateBatch`, `ScheduleNames`, `ScheduledRunRecorder`(모양·잇기·상한·세그먼트·경합), 에이전트 안 귀속, `ScheduledWindowMerger`, 옵션·메트릭 | 가짜 시계 주입, 임시 디렉터리, 래치로 순서를 고정한 경합 테스트 |
| 통합 (`integrationTest`) | 실제 Spring Kafka/AMQP 배치 리스너 타입과 `ScheduledMethodRunnable`·Quartz `Job`(추상 상위 클래스 포함) 위빙 | ByteBuddy self-attach, 기존 `MessagingWeaveIT` 방식 |
| 포크 E2E (`e2e` 태그) | 실제 shaded jar를 붙인 자식 JVM에서 순차·병렬 `@Scheduled`, Kafka 배치(단일 키·섞인 키) | 1장의 실험을 회귀 테스트로 옮김. 옵션을 끄면 실패하는지 확인 |
| 회귀 | 기본 설정에서 기존 스위트 전체 | `:agent:test :agent:integrationTest :agent:e2eTest :agent:e2eCondyTest :agent:e2eJakartaTest`, 테스트킷 4개 모듈, `:gradle-plugin:test`. main 소스는 `javac --release 8`로 Java 8 API만 쓰는지 따로 확인 |

## 9. 외부 리뷰 반영 (개정 2)

리뷰어: Gemini Neon, GPT Terra (기준 `43486bb`). 판정은 설계 needs_revision 2건, 계획 needs_revision 1건 +
approved_with_conditions 1건이었다.

| 항목 | 처리 | 반영 위치 / 기각 근거 |
|---|---|---|
| A1 Quartz 매처가 `QuartzJobBean`을 놓침 | 반영 | 4.3 위빙 표, BSA-REQ-010. 타입에서 추상을 빼지 않고 메서드에서 추상·브리지를 뺀다 |
| A2 `end()`의 inFlight 제거와 색인 추가 사이 공백 | 반영 | 4.3 수명주기, BSA-REQ-016 |
| A3 잇기의 순서·축출 결함 | 반영 | 4.3.1 (min/max, 꼬리로 이동, `truncatedBefore = max`, 비교는 이하) |
| A4 overflow 누적의 동시성·손실 | 반영 | 4.3.2. 잡별이 아니라 JVM당 overflow 하나로 줄여 버킷 수 문제도 없앴다 |
| A5 잡 이름 절단 충돌 | 반영 | 4.3 `ScheduleNames` |
| A6 리포트 시점 병합의 경로 안전·오류 동작 | 반영 | 4.4.2, BSA-REQ-031 |
| A7 테스트킷 창 기록의 상태·동시성 | 반영 | 4.4.3, BSA-REQ-032 (JVM별 파일, 제어 URL과 무관) |
| B1 넘겨받은 빈 trace store 누적 | 반영 | 4.3, BSA-REQ-012 (비어 있으면 진입 시 버림) |
| B2 섞인 배치 병합과 stop의 경합 | 반영 | 4.1 진행 중 출처, BSA-REQ-005 |
| B3 종료 훅 덤프에서의 스케줄 귀속 범위, 메서드 이름 불일치 | 반영 | 4.4.1, BSA-REQ-021 (`onTestClosing(store, now, explicitStop)`로 통일) |
| B4 넘겨받기를 store가 비어 있을 때로 한정 | **기각** | 기본 `includes=*`에서 Spring 래퍼가 먼저 probe를 남겨 OTel + Spring에서 넘겨받기가 동작하지 않게 된다. 남는 경우는 7장에 적었다 |
| B5 `InProcessBridge.resolve()`의 try 분리 | 반영 | 4.4.3, BSA-REQ-042 |
| B6 `ControlEndpoint` 배선, flush 데몬 종료 | 반영 | stop 시 색인 flush를 없애 배선 자체가 필요 없다(4.3.1). 데몬은 graceful 종료(4.6) |
| B7 advice 클래스 분리, 테스트 이름 불일치 | 반영 | 4.3, 3장의 테스트 이름 |
| B8 중첩 어댑터 이중 집계, 집계 경계 | 반영 | 4.2 1번, BSA-REQ-006, BSA-REQ-022 |
| B9 종료 순서, 옵션 검증 시점, 출력 트리, 회귀 명령 | 반영 | 4.5, 4.6, 8장 |
| C1 등록된 키 + 안전하지 않은 키 | 반영 | 4.2 3번, BSA-REQ-004 (전체 차단) |
| C1 등록된 키 + 미등록 키 | **계약으로 명시** | 차단하지 않는다. 먼저 끝난 테스트의 남은 메시지가 다른 테스트의 귀속을 실행마다 바꾸기 때문이다(4.2, BSA-REQ-003) |
| C2 모양 exec 첫 쓰기 실패 복구 | 반영 | 4.3.2, BSA-REQ-013 |
| C3 Gradle·Maven 플러그인에 옵션 추가 | **기각** | 두 플러그인은 지금도 고급 옵션(`testKeyHeader` 등)을 다루지 않는다. 이번 옵션만 넣으면 일관되지 않는다(4.5) |
| C4 색인 줄 상한 도달 뒤 조용한 누락 | 반영 | 4.3.1 세그먼트, BSA-REQ-017, 4.4.2 경고 |
| testseam/pjacoco main으로 rebase | **이번에 하지 않음** | 사용자가 이 저장소에서 작업하라고 지시했다. 옮길 때 전제를 다시 확인한다(문서 머리말) |

## 10. 실제 앱 검증 (2026-12-22)

리뷰와 단위·통합 테스트로는 "Spring 6.1+ · OTel javaagent와의 실제 상호작용"을 확인하지 못했다. 그래서
실제 Spring Boot 앱에 시계로 도는 잡을 로컬에서만 추가해(원본 저장소는 건드리지 않음) 에이전트를 붙여
돌렸다. 두 테스트를 동시에 시작해 하나만 `scheduled=true`로 표시하고, 잡이 일하게 한 뒤 stop했다.

| 앱 (저장소) | Spring Framework | 추적기 | 캡처 끔 | 캡처 켬 |
|---|---|---|---|---|
| tainted-spring-notification (Boot 3.3.5) | 6.1.14 | 없음 | 잡 코드가 `_ambiguous`로 감 | 표시한 테스트 exec에 들어감 |
| 같음 | 6.1.14 | OTel javaagent 2.11.0 (`run()` 밖에서 scope) | 잡 코드가 traceId exec 15개로 감 | 표시한 테스트 exec에 들어감, 남는 traceId exec 0개 |
| 같음 + `micrometer-tracing-bridge-brave` | 6.1.14 | Micrometer + Brave (`run()` 안에서 scope) | 잡 코드가 traceId exec 15개로 감 | 표시한 테스트 exec에 들어감, 남는 traceId exec 0개 |
| backend-samples/spring-petclinic (Boot 4.0.0) | 7.0.1 | 없음 | 잡 코드가 `_ambiguous`로 감 | 표시한 테스트 exec에 들어감 |
| 같음 | 7.0.1 | OTel javaagent 2.34.0 | 잡 코드가 traceId exec로 감 | 표시한 테스트 exec에 들어감 (traceId exec에 남은 잡 클래스 1건은 기동 중 생성자) |
| Spring Batch 6.1.1 공식 샘플 `BatchMetricsApplication` (Boot 없음, `@Scheduled` 3개가 배치 잡을 실행) | 7.1.1 | 없음 | 잡 코드가 `_ambiguous`로 감 | 표시한 테스트 exec에 `JobScheduler`와 두 배치 잡의 스텝이 들어감 |
| 같음 | 7.1.1 | OTel javaagent 2.34.0 | 잡 코드가 traceId exec 9개로 감 | 표시한 테스트 exec에 들어감 (traceId exec에 남은 1건은 기동 trace) |
| 같은 샘플의 `JobLauncherDetails`(`QuartzJobBean`)를 실제 Quartz 2.5.2 스케줄러로 실행 | 7.1.1 | 없음 | 잡 코드가 `_ambiguous`로 감 | 표시한 테스트 exec에 잡과 그 잡이 돌린 배치 스텝이 들어감 |
| 같음 | 7.1.1 | OTel javaagent 2.34.0 | 잡 코드가 traceId exec 3개로 감 | 표시한 테스트 exec에 들어감 (traceId exec에 남은 1건은 기동 trace) |

모든 조합에서 표시하지 않은 테스트에는 잡 코드가 들어가지 않았다. 조합마다 1회 실행했다.

Spring Batch 샘플에서 따로 확인된 것:

- `@Scheduled` 메서드 3개가 각자의 잡 이름(`…JobScheduler#launchJob1` 등)으로 따로 기록됐다.
- 스케줄 메서드가 `JobOperator.start`로 배치 잡을 동기 실행하면, 그 잡의 스텝 코드도 같은 스케줄 실행으로
  잡힌다.
- Quartz 워커가 겹쳐 돌아 먼저 시작한 실행이 나중에 끝나도 구간이 맞게 남았다.
- **Quartz 잡 객체의 생성과 속성 주입은 잡히지 않는다.** Quartz는 `execute` 전에 잡 인스턴스를 만들고
  JobDataMap으로 setter를 부른다. 이 4개 probe는 `execute` 밖이라 컨텍스트 없이 돌았다(7장).
- 샘플의 Quartz XML 설정은 없어진 클래스(`CronTriggerBean`, `JobDetailBean`)를 가리켜 그대로는 뜨지 않는다.
  그래서 같은 잡 클래스를 현재의 팩토리 빈으로 연결하는 설정을 로컬에서 추가했다. `BatchMetricsApplication`은
  코드를 바꾸지 않고 `-parameters` 컴파일 옵션만 켰다(없으면 에이전트 없이도 뜨지 않는다).

**이 검증에서 찾은 결함.** OTel javaagent를 붙이면 Spring `@Scheduled` 캡처가 전혀 동작하지 않았다
(`scheduledRuns=0`, 경고도 없음).

- 원인: OTel javaagent는 모든 `Runnable` 구현체에 런타임에 만든 인터페이스
  (`VirtualFieldAccessor$…`)를 덧붙인다. 이 인터페이스는 클래스 파일이 없다. Byte Buddy 기본 설정은
  변환 대상의 메서드 그래프 전체를 만들면서 상위 타입을 클래스 파일에서 찾으므로
  `ScheduledMethodRunnable` 변환이 `NoSuchTypeException`으로 실패했고, 기본 리스너가 없어 조용히 넘어갔다.
- 수정 (`ScheduleInboundActivator`):
  - `MethodGraph.Compiler.ForDeclaredMethods`로 선언된 메서드만 본다(advice를 붙이는 데 충분하다).
  - Quartz 타입 매처를 `failSafe(hasSuperType(..))`에서 `HasSuperTypeNamed`로 바꿨다. 이름을 먼저 보고,
    해석할 수 없는 상위 타입은 건너뛴다(그런 인터페이스가 `Job`보다 앞에 있으면 전체가 불일치로 끝났다).
  - 변환 실패를 클래스당 한 번 경고한다(최대 20개).
- 회귀 테스트:
  - `ScheduleWeaveIT#jobWithAnInterfaceThatHasNoClassFileIsWoven` — 클래스 파일이 없는 인터페이스를 가진
    잡을 런타임에 만들어 재현한다. 항상 돈다.
  - `ScheduledRunOtelE2E` — 실제 OTel javaagent와 실제 Spring 스케줄러를 붙인 포크 E2E.
    `otelWeaveE2e` 태스크에 속하므로 OTel jar(`build/otel-agent/opentelemetry-javaagent.jar`)가 있을
    때만 돈다. 수정을 되돌리면 두 테스트 모두 실패하는 것을 확인했다.

**저장소 조사 결과.** `tainted-spring-*`와 `backend-samples`의 본 코드에는 `@Scheduled`, Quartz, Kafka 배치
리스너가 없다(`order-service`의 `BatchEventConsumer`는 목록 페이로드를 받는 레코드 리스너다). 그래서
잡을 로컬에서 추가했다. Postgres·Kafka가 필요한 서비스는 Docker가 없는 환경이라 띄우지 못했다.
