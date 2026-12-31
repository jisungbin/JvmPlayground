import kotlin.random.Random
import kotlin.system.exitProcess

private typealias Board = Array<IntArray>

private fun Board.copyBoard(): Board = Array(size) { this[it].clone() }

private data class Move(val top: Int, val left: Int, val bottom: Int, val right: Int) {
  // (왼쪽 위 X,Y) (오른쪽 아래 X,Y). X는 열, Y는 행이며 둘 다 1부터 시작한다.
  fun coordinates() = "(${left + 1},${top + 1}) (${right + 1},${bottom + 1})"
}

private data class Plan(val moves: List<Move>, val score: Int)

// 한 인자 안의 줄바꿈을 보존한다. 예: main(arrayOf("1 9\n4 6")).
// 크기를 명시하려면 앞에 행 수와 열 수를 별도 인자로 붙인다. 0은 이미 빈 칸이다.
private fun readBoard(args: List<String>): Board {
  val sized = args.size >= 3 && args[0].toIntOrNull() != null && args[1].toIntOrNull() != null
  val text = when {
    args.isEmpty() -> generateSequence(::readlnOrNull).takeWhile { it.isNotBlank() }.joinToString("\n")
    sized -> args.drop(2).joinToString("\n")
    else -> args.joinToString("\n")
  }.trim()
  require(text.isNotEmpty()) { "공백으로 열을, 줄바꿈으로 행을 구분해 격자를 입력하세요." }
  val spaces = Regex("\\s+")
  val lines = text.lines()
  val board = Array(lines.size) { r ->
    val tokens = lines[r].trim().split(spaces)
    IntArray(tokens.size) { c ->
      val token = tokens[c]
      require(token.length == 1 && token[0] in '0'..'9') { "R${r + 1}C${c + 1} 숫자 오류 '$token' (0~9)" }
      token[0] - '0'
    }
  }
  val cols = board.first().size
  for (r in board.indices) {
    require(board[r].size == cols) { "${r + 1}행은 ${board[r].size}열입니다. 필요한 열 수는 ${cols}입니다." }
  }
  if (sized) {
    require(args[0].toInt() == board.size && args[1].toInt() == cols) {
      "지정한 크기 ${args[0]}×${args[1]}와 입력한 격자 ${board.size}×$cols 가 다릅니다."
    }
  }
  return board
}

private class Solver(private val original: Board) {
  private val random = Random(42)
  private val rows = original.size
  private val cols = original[0].size
  private val sums = IntArray(cols)

  // 행 구간 압축(Row compression) + 슬라이딩 윈도우(Sliding window, 투 포인터).
  // 위·아래 행을 고정하고 열별 합을 누적한다. 음수가 없어 합이 10을 넘으면 왼쪽을
  // 줄여도 해를 놓치지 않는다. 빈 테두리는 같은 사과를 고르는 중복이므로 제외한다.
  // 한 판의 모든 후보를 O(행² × 열)에 열거한다. 제거된 내부의 빈 칸은 통과할 수 있다.
  private fun findMoves(board: Board): List<Move> {
    val candidates = ArrayList<Move>()
    for (top in 0 until rows) {
      sums.fill(0)
      for (bottom in top until rows) {
        var left = 0
        var total = 0
        var lastTop = -1
        var lastBottom = -1
        for (right in 0 until cols) {
          if (board[top][right] != 0) lastTop = right
          if (board[bottom][right] != 0) lastBottom = right
          sums[right] += board[bottom][right]
          if (sums[right] == 0) continue
          total += sums[right]
          while (left <= right && (total > 10 || sums[left] == 0)) {
            total -= sums[left++]
          }
          if (total == 10 && lastTop >= left && lastBottom >= left) {
            candidates.add(Move(top, left, bottom, right))
          }
        }
      }
    }
    return candidates
  }

  private fun Board.sumIn(move: Move): Int {
    var total = 0
    for (r in move.top..move.bottom) for (c in move.left..move.right) {
      total += this[r][c]
      if (total > 10) return total
    }
    return total
  }

  private fun Board.remove(move: Move): Int {
    var count = 0
    for (r in move.top..move.bottom) for (c in move.left..move.right) {
      if (this[r][c] != 0) {
        this[r][c] = 0
        count++
      }
    }
    return count
  }

  // 대규모 이웃 탐색(Large Neighborhood Search)의 파괴·복구 단계.
  // 기존 순서에서 일부 선택을 무작위로 빼고, 그 영향으로 합이 달라진 후속 선택도 버린다.
  // 남은 선택을 재생한 뒤 무작위 해 구성(Randomized Construction)으로 더 고를 수 없을 때까지 채운다.
  private fun rebuild(base: List<Move>): Plan {
    val board = original.copyBoard()
    val moves = ArrayList<Move>()
    var score = 0
    if (base.isNotEmpty()) {
      val omit = random.nextInt(base.size)
      val probability = random.nextDouble() * 0.05
      for ((i, move) in base.withIndex()) {
        if (i == omit || random.nextDouble() < probability || board.sumIn(move) != 10) continue
        score += board.remove(move)
        moves.add(move)
      }
    }
    while (true) {
      val candidates = findMoves(board)
      if (candidates.isEmpty()) return Plan(moves, score)
      val move = candidates.random(random)
      score += board.remove(move)
      moves.add(move)
    }
  }

  // 작은 판은 깊이 우선 탐색(DFS)과 중복 상태 제거를 쓴다. 원본의 각 사과에
  // 한 비트씩 배정하면, 같은 비트마스크는 점수와 이후 가능한 선택이 전부 같다.
  private fun searchSmall(initial: Plan, apples: Int, deadline: Long): Plan {
    val seen = HashSet<Int>()
    val path = mutableListOf<Move>()
    var best = initial

    fun visit(board: Board, score: Int) {
      if (score > best.score) best = Plan(path.toList(), score)
      if (best.score == apples || System.nanoTime() >= deadline) return
      var mask = 0
      for (r in board.indices) for (c in board[r].indices) {
        if (original[r][c] != 0) mask = 2 * mask + if (board[r][c] != 0) 1 else 0
      }
      if (!seen.add(mask)) return
      for (move in findMoves(board)) {
        val next = board.copyBoard()
        path.add(move)
        visit(next, score + next.remove(move))
        path.removeAt(path.lastIndex)
      }
    }

    visit(original, 0)
    return best
  }

  // 다중 시작 지역 탐색(Multi-start local search). 동점은 받아들이고, 국소 최적점에서
  // 벗어나도록 1~2점 손해도 낮은 확률로 허용한다. 정체되면 처음 또는 최고 기록에서
  // 다시 시작한다. 시간 제한이 있는 휴리스틱이므로 최적해나 150점 달성을 보장하지 않는다.
  fun solve(millis: Long): Plan {
    val deadline = System.nanoTime() + millis * 1_000_000
    val apples = original.sumOf { row -> row.count { it != 0 } }
    var current = rebuild(emptyList())
    if (current.moves.isEmpty() || current.score == apples) return current
    if (apples <= 20) return searchSmall(current, apples, deadline)

    var best = current
    var stalled = 0
    while (best.score < apples && System.nanoTime() < deadline) {
      val restart = stalled >= 1200
      val next = when {
        !restart -> rebuild(current.moves)
        random.nextBoolean() -> rebuild(emptyList())
        else -> rebuild(best.moves)
      }
      stalled = if (restart || next.score > current.score) 0 else stalled + 1
      val loss = current.score - next.score
      if (restart || loss <= 0 || (loss <= 2 && random.nextInt(25) == 0)) current = next
      if (next.score > best.score) best = next
    }
    return best
  }
}

// 원본에서 전체 순서를 재생해 검증을 마친 뒤에만 드래그 좌표를 한 줄씩 출력한다.
private fun printVerified(original: Board, plan: Plan) {
  val board = original.copyBoard()
  var score = 0
  plan.moves.forEachIndexed { index, move ->
    var total = 0
    for (r in move.top..move.bottom) for (c in move.left..move.right) {
      total += board[r][c]
      if (board[r][c] != 0) score++
      board[r][c] = 0
    }
    check(total == 10) { "${index + 1}번째 선택의 합이 $total 입니다." }
  }
  check(score == plan.score)
  for (move in plan.moves) println(move.coordinates())
}

/**
 * 사과 게임의 숫자 격자를 읽고, 제한 시간 안에 찾은 최고 점수의 드래그 순서를 출력한다.
 *
 * 목표는 150점이다. 150점에 도달해도 시간이 남고 더 지울 수 있다면 탐색을 계속한다.
 * **출력 순서대로 선택하면 매번 합이 10이 됨을 검증한다. 최적해나 150점 달성은 보장하지 않는다.**
 *
 * ## 게임 규칙과 점수
 *
 * 한 번의 드래그는 격자의 행과 열에 평행한 직사각형 하나를 선택한다. 두 모서리와
 * 테두리를 포함해 그 안에 남아 있는 사과를 전부 더한 값이 정확히 10이어야 한다.
 * 내부의 특정 사과만 건너뛸 수 없다. 한 행이나 한 열만 차지하는 직사각형도 허용한다.
 *
 * 선택한 사과는 각 칸에서 사라지고 그 자리는 0으로 남는다. 주변 사과는 이동하지 않으며
 * 새 사과가 생기지 않는다. 이후의 직사각형은 이미 비어 있는 칸을 가로지를 수 있다.
 * 사과 하나당 1점을 얻으므로 어떤 시점의 점수는 처음 사과 수에서 현재 사과 수를 뺀 값이다.
 *
 * 한 번에 가장 많이 지우는 선택이 최종 점수를 낮출 수도 있다. 예를 들어 한 줄에
 * `7 3 2 5 5`가 있을 때 가운데 `3 2 5`를 먼저 지우면 `7`과 `5`만 남아 3점으로 끝난다.
 * 대신 `7 3`과 마지막 `5 5`를 차례로 지우면 4점을 얻는다. 따라서 완성된 순서의 총점을 비교한다.
 *
 * ## 입력과 출력
 *
 * 숫자 하나가 한 칸이다. 1부터 9까지는 사과의 숫자이고 0은 빈칸이다. 열은 공백으로,
 * 행은 줄바꿈으로 구분한다. 모든 행의 열 수가 같아야 한다. `readBoard`가 격자 크기를
 * 추론하며, 행 수와 열 수를 따로 지정한 경우에는 실제 크기와 일치하는지도 검사한다.
 *
 * 아래 호출은 같은 격자를 전달한다. 두 번째 호출은 탐색 시간을 5초로 지정한다.
 *
 * ```kotlin
 * main(arrayOf("2 1 3\n2 9 3"))
 * main(arrayOf("--ms=5000", "2", "3", "2 1 3\n2 9 3"))
 * ```
 *
 * 표준 출력에는 드래그 한 번당 한 줄씩 `(왼쪽X,위쪽Y) (오른쪽X,아래쪽Y)`만 기록한다.
 * 왼쪽 위 칸은 `(1,1)`이며 X는 오른쪽으로 증가하는 열 번호, Y는 아래로 증가하는 행 번호다.
 * 내부 배열은 0부터 시작하는 행·열 순서이므로 `Move.coordinates`에서 순서를 바꾸고 1을 더한다.
 * 선택할 수 있는 직사각형이 없으면 표준 출력은 비어 있다.
 *
 * 위 예제의 출력은 다음과 같다.
 *
 * ```text
 * (2,1) (2,2)
 * (1,1) (3,2)
 * ```
 *
 * 첫 드래그로 가운데 열의 1과 9를 제거한다. 그제야 전체 격자의 합이 20에서 10으로
 * 줄어들어 두 번째 드래그로 네 모서리의 사과를 지울 수 있다. 총점은 6점이다.
 * 이처럼 앞선 선택이 다음 선택의 조건을 만들므로 출력 순서를 그대로 유지해야 한다.
 *
 * ## 1. 현재 격자에서 직사각형 찾기
 *
 * `findMoves`는 **행 구간 압축(Row Compression)** 과 **슬라이딩 윈도우(Sliding Window)** 를
 * 결합한다. 위쪽 행을 고정한 뒤 아래쪽 행을 한 줄씩 내리며 각 열의 구간 합을 갱신한다.
 * 이때 연속된 열의 구간 합을 더하면 해당 직사각형의 모든 칸을 더한 값과 같다.
 *
 * 오른쪽 경계를 한 열씩 늘리면서 합이 10을 넘으면 왼쪽 경계를 오른쪽으로 옮긴다.
 * 모든 값이 0 이상이므로 이미 10을 넘은 구간은 오른쪽을 더 늘려도 10으로 줄어들 수 없다.
 * 따라서 두 경계를 되돌릴 필요가 없다. 합이 10인 구간 중 네 변에 각각 사과가 있는 것만
 * 남긴다. 빈 테두리를 잘라도 같은 사과를 지우므로 같은 선택을 중복해서 세지 않는다.
 * 직사각형 내부에는 빈칸이 몇 개든 있을 수 있다.
 *
 * 행 수를 R, 열 수를 C, 후보 수를 K라고 하자. 행 경계의 조합은 `O(R²)`개이고 각 조합에서
 * 양쪽 열 경계는 각각 최대 C번 전진한다. 후보 열거 한 번에 `O(R² × C)` 시간과
 * 격자 외에 `O(C + K)` 공간이 든다. 전체 탐색에서는 격자가 바뀔 때마다 후보를 다시 구한다.
 *
 * ## 2. 초기 선택 순서 만들기
 *
 * `rebuild`는 원본의 복사본에서 시작한다. 초기에는 유지할 선택이 없으므로 현재 가능한
 * 직사각형 중 하나를 균등하게 뽑아 지우고, 더 고를 수 없을 때까지 반복한다.
 * 이 과정을 **무작위 해 구성(Randomized Construction)** 이라고 한다. 각 후보를 뽑을 확률은
 * 그 안에 든 사과 수와 무관하다. 한 번도 선택할 수 없거나 전부 지웠다면 바로 종료한다.
 *
 * ## 3. 처음부터 사과가 20개 이하인 경우
 *
 * `searchSmall`은 초기 순서를 현재 최고 기록으로 두고 **깊이 우선 탐색(DFS)** 을 수행한다.
 * 가능한 직사각형마다 현재 격자를 복사해 해당 사과를 지우고 다음 선택을 탐색한다.
 * 재귀 호출에서 돌아오면 경로의 마지막 선택을 빼고 다른 후보를 시도한다.
 *
 * 원본의 사과마다 한 비트를 할당해 남아 있으면 1, 사라졌으면 0으로 표시한다.
 * 같은 비트마스크에 도달한 두 경로는 점수와 앞으로 가능한 선택이 모두 같으므로
 * 방문한 상태는 다시 탐색하지 않는다. 처음 사과가 N개라면 상태 수의 상한은 `2^N`이다.
 * 모든 상태를 탐색하거나 사과를 전부 지우면 최적해다. 시간이 먼저 소진되면 그때까지의
 * 최고 기록을 사용한다. 탐색 방식은 최초 사과 수로 결정하며 도중에 전환하지 않는다.
 *
 * ## 4. 처음에 사과가 20개를 초과하는 경우
 *
 * `solve`는 **대규모 이웃 탐색(Large Neighborhood Search)** 으로 선택 순서의 일부를
 * 바꾸고, **다중 시작 지역 탐색(Multi-start Local Search)** 으로 여러 출발점에서 개선을 시도한다.
 *
 * 1. **파괴** — 기존 순서에서 무작위로 한 선택을 빼고, 나머지도 이번 반복에서 정한
 *    0% 이상 5% 미만의 확률로 각각 생략한다.
 * 2. **재생** — 원본에서 남은 선택을 원래 순서대로 적용한다. 앞선 제거가 생략되면
 *    뒤쪽 직사각형 안에 사과가 더 남을 수 있다. `sumIn`으로 그 시점의 합을 확인하고
 *    10이 아닌 선택은 건너뛴다.
 * 3. **복구** — 재생을 마친 격자에서 새 후보를 찾아 무작위로 선택하며 순서를 완성한다.
 * 4. **채택** — 평소에는 현재 점수 이상이면 새 순서로 교체한다. 더 나은 순서에 도달할
 *    여지를 남기기 위해 1~2점 낮은 순서도 1/25 확률로 받아들인다. 최고 기록은 별도로 보존한다.
 * 5. **재시작** — 현재 점수를 넘는 제안이 1,200회 연속 없으면 같은 확률로 처음부터
 *    새 순서를 만들거나 최고 기록의 일부를 바꾼다. 재시작한 순서는 점수에 관계없이 채택한다.
 *
 * 난수 시드는 42로 고정되어 있다. 시간 안에 완료되는 반복 횟수는 실행 환경에 따라 달라져
 * 같은 격자에서도 결과가 달라질 수 있다. 시간은 DFS 방문 시점과 지역 탐색 반복 사이에
 * 확인하므로 진행 중인 순서 구성과 마지막 검증까지 포함한 실행 시간은 설정값을 넘을 수 있다.
 *
 * ## 5. 출력 전 순서 검증
 *
 * `printVerified`는 원본 격자를 다시 복사해 첫 선택부터 재생한다. 매번 직사각형 안의
 * 모든 칸을 순회하며 지우기 직전의 숫자를 더하고, 0이 아닌 칸만 점수에 넣은 뒤 0으로 바꾼다.
 * 따라서 각 단계가 끝나면 복사본에는 그때까지 선택한 직사각형 밖의 사과만 남는다.
 * 모든 단계에서 합이 10이고 다시 센 점수가 탐색 기록과 일치해야 첫 좌표를 출력한다.
 * 검증이 실패하면 중간까지의 좌표도 출력하지 않는다.
 *
 * @param args 선택적인 첫 인자 `--ms=밀리초`(기본 2500, 허용 범위 1~3600000),
 *   선택적인 행 수와 열 수 두 인자, 줄바꿈을 포함한 격자 문자열 순으로 전달한다.
 *   격자 인자를 생략하면 표준 입력에서 빈 줄이나 입력 끝까지 읽는다.
 *   잘못된 입력은 표준 오류에 사유를 쓰고 종료 코드 1로 종료한다.
 */
fun main(args: Array<String>) {
  try {
    val budget = args.firstOrNull()?.takeIf { it.startsWith("--ms=") }
    val millis = budget?.let { it.substringAfter('=').toLongOrNull() ?: -1L } ?: 2500L
    require(millis in 1..3_600_000L) { "--ms에는 1~3600000 사이의 밀리초를 입력하세요." }
    val board = readBoard(if (budget == null) args.toList() else args.drop(1))
    printVerified(board, Solver(board).solve(millis))
  } catch (e: IllegalArgumentException) {
    System.err.println("입력 오류: ${e.message}")
    exitProcess(1)
  }
}
