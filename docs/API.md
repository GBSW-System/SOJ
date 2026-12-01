# SOJ API 사용법

이 문서는 문제를 만들고 게시한 뒤, 사용자가 Python 코드를 제출하고 채점 결과를 확인하는 과정을 설명합니다. 터미널 예제는 Bash 또는 Zsh와 `curl`, `jq`를 사용합니다.

브라우저에서는 `/api/soj/workspace?problemId=7`에서 문제 7번을 열 수 있습니다. 문제 번호를 바꿔서 사용할 수 있고, `oj.self` 위임 토큰을 연결하면 문제 분해 전략 작성, 제출 버전 조회, 전략 피드백, 문제별 AI 채팅을 이용할 수 있습니다.

## 접속 주소

SOJ의 기본 주소는 `http://127.0.0.1:8082/api/soj`입니다. `SOJ/.env`에서 `SERVER_PORT`를 바꿨다면 해당 포트를 사용하세요. 아래 표의 경로는 `/api/soj` 뒤에 붙입니다.

```bash
SOJ_URL=http://127.0.0.1:8082/api/soj
CORE_URL=http://127.0.0.1:8080/api/sbe

curl -fsS "$SOJ_URL/health"
curl -fsS "$SOJ_URL/languages"
```

`CORE_URL`은 SBackEnd 접속 주소에 맞춰 바꾸세요. `/health`에서 `status`가 `UP`이면 SOJ가 DB에 연결된 상태입니다. `judgeLanguages`에 `PY3`가 있으면 연결된 워커가 Python 3를 지원합니다. `/languages`는 등록된 언어의 `code`와 `displayName` 목록을 반환합니다. 문제별 제출 가능 언어는 문제 응답의 `languages`에서 확인합니다. [서버 및 워커 실행 방법](../README.md)

## 인증받기

공개 문제와 언어는 토큰 없이 조회합니다. 제출과 개인 테스트케이스에는 `oj.self` 위임 토큰이 필요하고, 문제 관리와 재채점에는 `oj.manage` 위임 토큰이 필요합니다. 관리 위임을 발급받는 사용자에게는 SBackEnd의 `school.oj.manage` 권한이 있어야 합니다.

1. SBackEnd의 `POST /api/sbe/auth/login`에 `loginId`와 `password`를 보내 `accessToken`을 받습니다.
2. `accessToken`으로 SBackEnd의 `POST /api/sbe/me/delegations`를 호출합니다. `serviceId`에는 코어에 등록된 SOJ 서비스의 숫자 ID를 넣습니다. 서버 설정에서는 이 값이 `SBE_SERVICE_ID`에 해당합니다.
3. 위임 응답의 `token`을 SOJ 요청의 `Authorization: Bearer <token>` 헤더에 넣습니다. 위임 토큰은 최대 5분 동안 유효하고, 원래 사용자 세션이 먼저 만료되면 함께 만료됩니다.

아래 예제는 로그인으로 받은 `accessToken`을 터미널에 보이지 않게 입력받고, 각 범위의 위임 토큰을 변수에 저장합니다. 문제 관리가 필요할 때 `MANAGE_TOKEN`을 발급받으세요. [코어 인증 API](../../SBackEnd/docs/CoreAPI.md#identity) · [SOJ 서비스 등록에 참고할 연동 가이드](../../SBackEnd/docs/HowToContain.md)

```bash
printf 'SOJ 서비스 ID: '
read -r SOJ_SERVICE_ID
printf '코어 accessToken: '
read -r -s ACCESS_TOKEN
printf '\n'

issue_soj_token() {
  jq -n --argjson serviceId "$SOJ_SERVICE_ID" --arg scope "$1" '{serviceId: $serviceId, scope: $scope}' |
    curl -fsS "$CORE_URL/me/delegations" \
      -H @<(printf 'Authorization: Bearer %s\n' "$ACCESS_TOKEN") --json @- |
    jq -er '.token'
}

SELF_TOKEN=$(issue_soj_token oj.self)
```

```bash
MANAGE_TOKEN=$(issue_soj_token oj.manage)
```

### 코어 채팅 화면에 SOJ 폴더 표시

SOJ의 `/chat/ai-folders`에서는 문제 폴더 ID가 항상 `0`입니다. SBackEnd의 사용자 채팅 화면에도 기존처럼 이 폴더와 `sojProblemId`를 표시하려면 코어 DB의 공용 폴더 목록에 다음 설정을 넣습니다. 기존에 SOJ가 등록된 DB는 코어 마이그레이션이 이 설정을 이전합니다.

```sql
INSERT INTO chat_ai_collection_views (service_code, folder_id, title, external_id_alias)
VALUES ('soj', 0, 'SOJ 문제', 'sojProblemId')
ON CONFLICT (service_code) DO NOTHING;
```

## API 목록

| 메서드와 경로 | 위임 범위 | 성공 응답과 동작 |
|---|---|---|
| `GET /health` | 공개 | `200` · DB 상태와 연결된 워커의 언어 |
| `GET /languages` | 공개 | `200` · 언어 코드와 표시 이름 배열 |
| `GET /problems` | 공개 | `200` · 게시된 문제 목록 |
| `GET /problems/{id}` | 공개 | `200` · 게시 버전의 본문, 입출력 설명, 예제, 힌트, 허용 언어 |
| `POST /submissions` | `oj.self` | `201` · 제출 접수, `{id, solutionVersion}` |
| `GET /submissions` | `oj.self` | `200` · 내 제출 목록 |
| `GET /submissions/{id}` | `oj.self` | `200` · 제출 정보와 최신 채점 시도 |
| `GET /submissions/{id}/source` | `oj.self` | `200` · `{submissionId, language, sourceCode}` |
| `GET /submissions/{id}/attempts` | `oj.self` | `200` · 채점 시도 배열, 최신 시도부터 반환 |
| `GET /submissions/{id}/attempts/{attemptNo}` | `oj.self` | `200` · `{attempt, compileLog, testCases}` |
| `GET /problems/{id}/my-test-cases` | `oj.self` | `200` · 해당 문제의 내 개인 테스트케이스 목록 |
| `POST /problems/{id}/my-test-cases` | `oj.self` | `201` · `{input, output}`을 현재 게시 버전에 저장하고 상세 반환 |
| `GET /problems/{id}/my-test-cases/{caseId}` | `oj.self` | `200` · 개인 테스트케이스 상세 |
| `DELETE /problems/{id}/my-test-cases/{caseId}` | `oj.self` | `204` · 내 개인 테스트케이스 삭제 |
| `GET /problems/{id}/solution-versions` | `oj.self` | `200` · 내 제출 버전 목록 |
| `GET /problems/{id}/solution-versions/{version}` | `oj.self` | `200` · 제출 당시의 전략·소스 코드·전략 피드백 |
| `POST /problems/{id}/solution-versions/{version}/strategy-feedback` | `oj.self` | `200` · 저장된 전략의 근접도·피드백을 생성하거나 기존 결과 반환 |
| `GET /chat/ai-folders` | `oj.self` | `200` · 내 SOJ 폴더 `0` |
| `GET /chat/ai-folders/0/sessions` | `oj.self` | `200` · 내가 연 문제별 채팅 목록 |
| `POST /chat/ai-folders/0/sessions/{id}` | `oj.self` | `200` · 게시된 문제 채팅을 열거나 같은 채팅 반환 |
| `GET /chat/ai-folders/0/sessions/{id}/messages` | `oj.self` | `200` · 해당 문제의 내 대화 기록 |
| `POST /chat/ai-folders/0/sessions/{id}/ai-turns` | `oj.self` | `201` · 질문과 AI 답변을 같은 문제 채팅에 저장 |
| `GET /admin/problems` | `oj.manage` | `200` · 초안을 포함한 문제 목록 |
| `POST /admin/problems` | `oj.manage` | `201` · `{code, revision}`으로 첫 버전 생성 |
| `GET /admin/problems/{id}/revisions` | `oj.manage` | `200` · 문제 버전 목록 |
| `GET /admin/problems/{id}/revisions/{revision}` | `oj.manage` | `200` · `{detail, testCases}`로 버전 상세와 공식 테스트케이스 조회 |
| `POST /admin/problems/{id}/revisions` | `oj.manage` | `201` · 새 버전 생성 |
| `PUT /admin/problems/{id}/publish` | `oj.manage` | `200` · `{revision, expectedPublishedRevision}`으로 게시 |
| `POST /admin/submissions/{id}/rejudge` | `oj.manage` | `202` · 제출 당시 문제 버전으로 재채점 예약, `{submissionId, attemptNo}` |

### 목록에서 다음 페이지 보기

문제, 제출, 개인 테스트케이스 목록은 `limit`을 1~100으로 지정할 수 있습니다. 기본값은 25입니다. 첫 요청에서는 `beforeId`를 생략하고, 다음 요청에는 응답의 `nextBeforeId`를 `beforeId`로 보냅니다. 응답의 `items` 배열은 ID가 큰 순서이며, 다음 페이지가 없으면 `nextBeforeId`가 `null`입니다. 관리자 문제 버전 목록은 버전 번호를 기준으로 `beforeRevision`과 `nextBeforeRevision`을 사용합니다.

```bash
curl -fsS "$SOJ_URL/problems?limit=10"
# 첫 응답의 nextBeforeId가 42일 때
curl -fsS "$SOJ_URL/problems?limit=10&beforeId=42"
```

## 입문 문제 만들고 게시하기

### 1. 초안 만들기

아래 본문을 `stamp-coupon.json`으로 저장합니다. `examples`와 `hints`는 배열에 입력한 순서대로 공개됩니다. 공식 채점용 `testCases`는 관리자 버전 상세에서 확인할 수 있습니다. `inputBase64`와 `outputBase64`에는 공백과 줄바꿈을 포함한 입력·정답의 원본 바이트를 Base64로 넣습니다. 예를 들어 `printf '10\n' | base64`로 `MTAK`를 만들 수 있습니다.

```json
{
  "code": "stamp-coupon",
  "revision": {
    "title": "스탬프 쿠폰",
    "statement": "스탬프를 10개 이상 모으면 쿠폰을 받을 수 있습니다. 쿠폰을 받을 수 있는지 출력하세요.",
    "inputDescription": "첫째 줄에 스탬프 수 N이 주어집니다. N은 0 이상 100 이하의 정수입니다.",
    "outputDescription": "쿠폰을 받을 수 있으면 YES, 받을 수 없으면 NO를 출력합니다.",
    "timeLimitMs": 1000,
    "memoryLimitKib": 65536,
    "languages": ["PY3"],
    "examples": [
      {"input": "7\n", "output": "NO\n", "explanation": "10개를 아직 모으지 못했습니다."},
      {"input": "10\n", "output": "YES\n", "explanation": "정확히 10개여도 쿠폰을 받습니다."}
    ],
    "hints": ["스탬프가 정확히 10개인 경우도 포함합니다.", "파이썬에서 >=는 크거나 같다는 뜻입니다."],
    "testCases": [
      {"inputBase64": "OQo=", "outputBase64": "Tk8K"},
      {"inputBase64": "MTAK", "outputBase64": "WUVTCg=="},
      {"inputBase64": "MTEK", "outputBase64": "WUVTCg=="}
    ]
  }
}
```

| 입력 항목 | 규칙 |
|---|---|
| `code` | 고유한 1~64자 코드. 소문자 영문 또는 숫자로 시작하며 이후에는 `-`, `_`도 사용 가능 |
| `title`, `statement` | 제목 1~200자와 문제 본문 필수. 본문은 UTF-8 기준 최대 256 KiB |
| `inputDescription`, `outputDescription` | 문자열 필수. 입력이 없는 문제는 입력 설명에 “입력은 없습니다.”라고 적을 수 있음 |
| `timeLimitMs`, `memoryLimitKib` | 각각 1~30,000 ms, 1~1,048,576 KiB |
| `languages` | `/languages`에 등록된 코드 1~64개. 중복 없이 입력 |
| `examples`, `hints` | 각각 최대 20개이며 생략 가능. 예제의 `explanation`도 생략 가능. 힌트 하나는 UTF-8 최대 8 KiB |
| `testCases` | 1~100개. Base64를 해제한 입력과 정답 각각 최대 1 MiB. 문제 생성·버전 추가의 전체 JSON 본문은 최대 8 MiB |

```bash
CREATED=$(curl -fsS "$SOJ_URL/admin/problems" \
  -H @<(printf 'Authorization: Bearer %s\n' "$MANAGE_TOKEN") --json @stamp-coupon.json)
printf '%s\n' "$CREATED" | jq .
PROBLEM_ID=$(jq -er '.id' <<< "$CREATED")
```

응답의 `id`는 문제 ID입니다. 신규 문제의 `revision`은 `1`이고 `publishedRevision`은 `null`입니다.

### 2. 게시하고 공개 응답 확인하기

첫 게시의 `expectedPublishedRevision`은 `null`입니다. 게시에 성공하면 응답의 `publishedRevision`이 `1`로 바뀌고, 공개 조회에서 이 버전이 보입니다.

```bash
curl -fsS -X PUT "$SOJ_URL/admin/problems/$PROBLEM_ID/publish" \
  -H @<(printf 'Authorization: Bearer %s\n' "$MANAGE_TOKEN") \
  --json '{"revision":1,"expectedPublishedRevision":null}'

curl -fsS "$SOJ_URL/problems/$PROBLEM_ID"
```

이미 게시된 문제를 수정할 때는 `POST /admin/problems/{id}/revisions`에 위 JSON의 `revision` 객체만 보냅니다. 응답에서 새 버전 번호인 `revision`과 현재 게시 번호인 `publishedRevision`을 확인하세요. 예를 들어 현재 게시 버전이 `1`이고 새 버전이 `2`라면 `PUT /admin/problems/{id}/publish`에 `{"revision":2,"expectedPublishedRevision":1}`을 보냅니다. 다른 관리자가 먼저 게시해서 `409`가 오면 현재 게시 버전을 다시 조회한 뒤 게시할 버전을 확인하세요.

## Python 코드 제출하고 결과 보기

기존 문제에 제출한다면 먼저 `GET /problems`에서 `PROBLEM_ID`로 사용할 문제 ID를 확인하세요. 아래 예제는 스탬프 쿠폰 문제에 `PY3`로 제출합니다. 프로그램은 `input()`으로 표준 입력을 읽고 `print()`로 정답을 출력합니다. `sourceCode`의 한도는 UTF-8 기준 64 KiB입니다.

```bash
REQUEST_KEY=$(uuidgen)
BODY=$(jq -n --argjson id "$PROBLEM_ID" \
  --arg source $'n = int(input())\nprint("YES" if n >= 10 else "NO")\n' \
  --arg strategy '숫자를 읽고 10 이상인지 비교한다.' \
  '{problemId: $id, language: "PY3", sourceCode: $source, decompositionStrategy: $strategy}')

RESULT=$(curl -fsS "$SOJ_URL/submissions" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN") \
  -H "Idempotency-Key: $REQUEST_KEY" --json "$BODY")
SUBMISSION_ID=$(jq -er '.id' <<< "$RESULT")

curl -fsS "$SOJ_URL/submissions/$SUBMISSION_ID" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")
```

`201`은 제출이 접수됐다는 뜻입니다. 응답의 `id`는 제출 ID, `solutionVersion`은 이 사용자가 이 문제에 제출한 버전 번호입니다. `Location` 헤더로 제출 상세 경로를 받을 수 있습니다. 전송을 재시도할 때 같은 UUID `Idempotency-Key`와 같은 본문을 보내면 `200`으로 기존 제출 ID와 버전 번호를 돌려줍니다. 같은 사용자가 같은 키에 다른 내용을 보내면 `409`를 받습니다.

상세 응답의 `latestAttempt.status`를 확인하세요. `PENDING`은 대기, `RUNNING`은 채점 중, `FINISHED`는 종료입니다. `FINISHED`일 때 `latestAttempt.verdict`가 최종 판정입니다. `AC`는 정답, `WA`는 오답, `CE`는 컴파일 오류입니다. 호환되는 워커가 연결되면 해당 문제 버전과 언어의 대기 제출을 처리합니다.

```bash
curl -fsS "$SOJ_URL/submissions?problemId=$PROBLEM_ID&status=FINISHED&verdict=AC" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS "$SOJ_URL/submissions/$SUBMISSION_ID/attempts/1" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")
```

제출 목록의 `status`와 `verdict`는 최신 채점 시도에 적용됩니다. 지원 판정값은 `AC`, `WA`, `CE`, `RTE`, `TLE`, `MLE`, `OLE`, `IR`, `IE`입니다. 시도 상세의 `testCases`에는 케이스 번호, 판정, 시간(ms), 메모리(KiB)가 들어갑니다. 재채점 후에는 제출 상세의 `latestAttempt.attemptNo` 또는 `/attempts`에서 받은 번호로 시도 상세를 조회하세요.

관리자는 아래 요청으로 제출 당시 문제 버전에 대해 새 채점을 예약할 수 있습니다. 이미 대기 또는 실행 중인 시도가 있으면 `409`입니다.

```bash
curl -fsS -X POST "$SOJ_URL/admin/submissions/$SUBMISSION_ID/rejudge" \
  -H @<(printf 'Authorization: Bearer %s\n' "$MANAGE_TOKEN")
```

## 제출 버전과 문제 해결 전략 피드백

`POST /submissions`에 선택 필드 `decompositionStrategy`를 보내면 소스 코드와 함께 제출 당시 전략이 저장됩니다. 전략은 UTF-8 최대 16 KiB, 소스 코드는 최대 64 KiB입니다. 각 사용자와 문제의 버전 번호는 `1`부터 시작하며 제출이 접수될 때 하나씩 늘어납니다. 멱등 재시도와 재채점은 기존 버전을 사용합니다. 기존 제출도 마이그레이션에서 제출 ID 순으로 버전이 매겨집니다.

버전 목록은 `beforeVersion`, `limit`을 받고 `{items, nextBeforeVersion}`을 반환합니다. `limit`은 기본 25이며 범위는 1~100입니다. 상세에는 버전 번호 `version`, 제출 ID `submissionId`, 문제 ID `problemId`, 제출 당시의 문제 개정 번호 `problemRevision`, `language`, `decompositionStrategy`, `sourceCode`, `submittedAt`, `strategyFeedback`이 들어갑니다.

```bash
VERSIONS_URL="$SOJ_URL/problems/$PROBLEM_ID/solution-versions"
curl -fsS "$VERSIONS_URL?limit=10" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

SOLUTION_VERSION=1
curl -fsS "$VERSIONS_URL/$SOLUTION_VERSION" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS "$VERSIONS_URL/$SOLUTION_VERSION/strategy-feedback" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN") \
  --json '{"allowExternalProcessing":true}'
```

피드백은 제출 당시 문제 개정의 공개 설명과 저장된 전략을 바탕으로 문제 분해, 요구사항 충족, 경계값, 효율성을 평가합니다. 결과 `{score, feedback, createdAt}`은 해당 풀이 버전에 저장되며, 생성 전의 `strategyFeedback`은 `null`입니다. 전략이 비어 있으면 `422`입니다. 같은 버전을 다시 요청하면 이미 저장된 결과를 반환하고, 아직 생성 중이면 `409`입니다. `score`는 0~100점의 접근법 근접도이며 실제 테스트의 채점 결과는 기존 제출 API에서 확인합니다.

## 폴더 0에서 문제별 AI 채팅 사용하기

각 사용자의 SOJ 폴더 ID는 `0`이고 채팅 번호는 문제 ID입니다. 예를 들어 문제 7번의 채팅은 `/chat/ai-folders/0/sessions/7`입니다. 열기 요청을 반복해도 같은 대화가 열립니다. 제출 버전을 바꾸어도 문제별 대화 기록은 이어집니다. SOJ 서비스 계정에 `chat.send`와 `oj.self` 범위가 있어야 하고, AI 요청을 보내는 사용자에게 코어의 `core.chat.ai.use` 권한이 필요합니다. [SBackEnd AI 설정](../../SBackEnd/docs/CoreAPI.md#chat)

SOJ가 문제 번호를 채팅에 연결하고 전략 피드백 기준을 적용합니다. 대화 저장, AI 호출과 사용량 제한은 SBackEnd의 공용 API를 이용합니다. 기존 문제 채팅과 제출별 피드백은 같은 SOJ 경로에서 계속 조회합니다.

```bash
curl -fsS "$SOJ_URL/chat/ai-folders" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

SESSION_URL="$SOJ_URL/chat/ai-folders/0/sessions/$PROBLEM_ID"
curl -fsS -X POST "$SESSION_URL" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS "$SESSION_URL/messages" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS "$SESSION_URL/ai-turns" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN") \
  --json '{"content":"이 버전에서 경계값 처리를 설명해 줘.","allowExternalProcessing":true,"solutionVersion":1}'
```

질문에는 현재 초안의 `decompositionStrategy`와 `sourceCode`를 직접 넣거나, 위 예제처럼 `solutionVersion`으로 내 제출 버전을 선택할 수 있습니다. 질문만 보낼 때는 세 필드를 생략합니다. 선택한 자료는 이번 답변을 만들 때 AI 제공자에 전송합니다. 채팅 기록에는 원래 질문과 답변이 저장되고, 전략 피드백은 위의 제출 버전 상세에서 봅니다.

`GET /chat/ai-folders/0/sessions`의 `beforeId`는 문제 ID이고, `/messages`의 `beforeId`와 `afterId`는 메시지 ID입니다. 메시지 커서는 하나씩 사용하며, 목록의 기본 크기는 20개이고 범위는 1~50개입니다. 메시지 페이지는 오래된 메시지부터 정렬됩니다.

## 개인 테스트케이스 저장하기

`input`과 `output`에 입력과 예상 출력을 UTF-8 문자열로 보냅니다. 각각 최대 1 MiB이며 공백과 줄바꿈이 그대로 저장됩니다. 내 테스트케이스는 연습용 데이터로 현재 게시 버전에 연결됩니다. 공식 제출은 관리자가 해당 버전에 등록한 테스트케이스로 채점합니다.

```bash
MY_CASES_URL="$SOJ_URL/problems/$PROBLEM_ID/my-test-cases"
SAVED=$(curl -fsS "$MY_CASES_URL" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN") \
  --json '{"input":"100\n","output":"YES\n"}')
CASE_ID=$(jq -er '.id' <<< "$SAVED")

curl -fsS "$MY_CASES_URL?limit=10" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS "$MY_CASES_URL/$CASE_ID" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")

curl -fsS -X DELETE "$MY_CASES_URL/$CASE_ID" \
  -H @<(printf 'Authorization: Bearer %s\n' "$SELF_TOKEN")
```

생성·상세 응답은 `id`, `problemId`, `problemRevision`, `input`, `output`, `createdAt`을 포함합니다. 목록의 `items`에는 입력·출력을 제외한 요약이 들어갑니다. 삭제에 성공하면 빈 `204` 응답이 반환됩니다.

## 오류 확인하기

오류 본문이 필요한 경우 예제의 `-fsS`를 `-i -sS`로 바꾸면 HTTP 상태와 서버 응답을 함께 볼 수 있습니다. SOJ가 요청을 처리하다 반환한 Problem Details 응답에서는 `status`, `title`, `detail`을 확인하세요.

| 상태 | 확인할 항목 |
|---|---|
| `400 Bad Request` | JSON 문법, 필수 필드, ID·커서와 페이지 크기, 제출 언어 코드나 요청 키 형식 |
| `401 Unauthorized` | 위임 토큰 누락, 형식 또는 만료 여부 |
| `403 Forbidden` | 위임 토큰의 scope 및 대상 서비스, 관리 작업에 필요한 권한 |
| `404 Not Found` | 게시된 문제, 요청한 버전 또는 본인 소유의 제출·테스트케이스가 있는지 |
| `409 Conflict` | 문제 코드 중복, 현재 게시 버전 변경, 제출 요청 키 충돌, 채점 데이터 누락 또는 이미 진행 중인 채점 |
| `413 Content Too Large` | JSON 본문 또는 제출 소스 크기 제한 |
| `415 Unsupported Media Type` | JSON 본문을 보낼 때 `Content-Type: application/json` 지정 여부 |
| `422 Unprocessable Content` | 현재 게시 버전의 `languages`에 제출 언어가 있는지 |
| `502 Bad Gateway` | 코어가 응답한 인증 데이터 형식 또는 서비스 ID |
| `503 Service Unavailable` | 코어 인증 연결, AI 제공자 설정, DB 상태 또는 게시 시 채점 데이터 저장 여부 |
