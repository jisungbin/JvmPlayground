import java.util.BitSet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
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

private const val ENDGAME = 20
private const val RESTART_AFTER = 1200
private const val COOLING_STEPS = 3000
private const val BEAM_WIDTH = 12
private const val BRANCHES_PER_NODE = 6
private const val CACHE_SIZE = 16_384
private val EMPTY = Plan(emptyList(), 0)

// 작업자는 선언 순서대로 배정한다. 순서를 바꾸면 사용할 전략과 전략별 난수 시드가 함께 바뀐다.
private enum class Strategy(val anneal: Boolean = false) {
  UNIFORM, BEAM, ANNEAL(true), REGIONAL(true)
}

private fun Board.liveSet(): BitSet {
  val live = BitSet()
  for (r in indices) for (c in this[r].indices) {
    if (this[r][c] != 0) live.set(r * this[r].size + c)
  }
  return live
}

// 위치 조건을 완화해 앞으로 얻을 수 있는 점수의 안전한 상한을 구한다.
private fun Board.upperBound(freq: IntArray = IntArray(10)): Int {
  freq.fill(0)
  var total = 0
  for (row in this) for (v in row) {
    freq[v]++
    total += v
  }
  val n = size * first().size - freq[0]
  var pairs = freq[5] / 2
  var missing = if (total % 10 == 0) 0 else 1
  var shortage = 0
  for (d in 1..4) {
    // 10-d 이상인 사과는 각각 d 이하의 서로 다른 사과가 적어도 하나 필요하다.
    shortage += freq[10 - d] - freq[d]
    missing = maxOf(missing, shortage)
    pairs += minOf(freq[d], freq[10 - d])
  }

  // k개를 지우는 데 쓸 수 있는 그룹 수는 k/2 이하이고, 두 개짜리 그룹이
  // 최대 pairs개이므로 (k + pairs)/3 이하이기도 하다. 남아야 하는 합을
  // 사과당 최대 9로 나눈 하한을 더 이상 강화할 수 없을 때까지 적용한다.
  while (true) {
    val k = n - missing
    val groups = minOf(k / 2, (k + pairs) / 3)
    val required = (total - 10 * groups + 8) / 9
    if (required <= missing) return k
    missing = required
  }
}

private class Solver(
  private val original: Board,
  private val strategy: Strategy,
  private val deadline: Long,
) {
  private val random = Random(42 + strategy.ordinal)
  private val rows = original.size
  private val cols = original[0].size
  private val apples = original.sumOf { row -> row.count { it != 0 } }
  private val sums = IntArray(cols)
  private val emptyRow = BooleanArray(rows)

  // 좌표 캐시의 크기는 칸 수의 제곱이므로 작은 판에만 둔다. 복구용 버퍼는 모든 판에서 재사용한다.
  private val cells = rows * cols
  private val rectangles = if (cells <= 512) arrayOfNulls<Move>(cells * cells) else null
  private val scratch = original.copyBoard()
  private val options = ArrayList<Move>()
  private val endings = HashMap<BitSet, Plan>()
  private val freq = IntArray(10)
  // 한 수에 최소 두 개를 지운다. 깊이별로 별도의 격자를 써서 형제 경로끼리만 메모리를 재사용한다.
  private val tailBoards = arrayOfNulls<Board>(ENDGAME / 2)
  private val tailMoves = Array(ENDGAME / 2) { ArrayList<Move>() }

  // 행 구간 압축(Row compression) + 슬라이딩 윈도우(Sliding window, 투 포인터).
  // 위·아래 행을 고정하고 열별 합을 누적한다. 음수가 없어 합이 10을 넘으면 왼쪽을
  // 줄여도 해를 놓치지 않는다. 빈 테두리는 같은 사과를 고르는 중복이므로 제외한다.
  // 한 판의 모든 후보를 O(행² × 열)에 열거한다. 제거된 내부의 빈 칸은 통과할 수 있다.
  private fun findMoves(board: Board, candidates: ArrayList<Move> = ArrayList()): List<Move> {
    candidates.clear()
    for (r in board.indices) emptyRow[r] = board[r].all { it == 0 }
    for (top in 0 until rows) {
      if (emptyRow[top]) continue
      sums.fill(0)
      for (bottom in top until rows) {
        if (emptyRow[bottom]) continue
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
            val index = (top * cols + left) * cells + bottom * cols + right
            val move = rectangles?.get(index) ?: Move(top, left, bottom, right).also {
              rectangles?.set(index, it)
            }
            candidates.add(move)
          }
        }
      }
    }
    return candidates
  }

  // 합이 10인지 판정하는 용도다. 음수가 없으므로 10을 넘으면 남은 칸은 확인하지 않는다.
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

  // 가중 저수지 샘플링(Weighted Reservoir Sampling). 추가 배열 없이 사과 수의 제곱에 비례해 뽑는다.
  private fun choose(board: Board, moves: List<Move>, weighted: Boolean, rng: Random = random): Move {
    if (!weighted || moves.size == 1) return moves.random(rng)
    var weight = 0
    var chosen = moves.first()
    for (move in moves) {
      var n = 0
      for (r in move.top..move.bottom) for (c in move.left..move.right) {
        if (board[r][c] != 0) n++
      }
      weight += n * n
      if (rng.nextInt(weight) < n * n) chosen = move
    }
    return chosen
  }

  // 아주 짧은 제한에서도 반환할 수 있도록 유효한 순서 하나를 먼저 확보한다.
  fun initial(): Plan {
    val seed = Random(42)
    val moves = ArrayList<Move>()
    var score = 0
    while (true) {
      val choices = findMoves(scratch, options)
      if (choices.isEmpty()) return Plan(moves, score)
      val move = choose(scratch, choices, weighted = true, rng = seed)
      moves.add(move)
      score += scratch.remove(move)
      if (apples > ENDGAME && System.nanoTime() >= deadline) return Plan(moves, score)
    }
  }

  // 비트마스크 DP + 분기 한정법. 같은 상태에서 얻을 수 있는 최적의 뒷부분을 재사용한다.
  // 시간 초과로 탐색을 중단한 상태는 캐시에 넣지 않는다.
  private fun endgame(board: Board, bound: Int = board.upperBound(freq), depth: Int = 0): Plan {
    if (bound < 2) return EMPTY
    if (depth == 0 && endings.size >= CACHE_SIZE) endings.clear()
    val key = board.liveSet()
    endings[key]?.let { return it }
    var best = EMPTY
    for (move in findMoves(board, tailMoves[depth])) {
      if (System.nanoTime() >= deadline) return best
      val next = tailBoards[depth] ?: Array(rows) { IntArray(cols) }.also { tailBoards[depth] = it }
      for (r in board.indices) board[r].copyInto(next[r])
      val count = next.remove(move)
      // 부모의 상한에서 방금 얻은 점수를 뺀 값과 새 격자의 상한 중 더 좁은 쪽을 쓴다.
      val limit = minOf(bound - count, next.upperBound(freq))
      if (count + limit <= best.score) continue
      val tail = endgame(next, limit, depth + 1)
      if (count + tail.score > best.score) {
        best = Plan(listOf(move) + tail.moves, count + tail.score)
        if (best.score == bound) break
      }
    }
    if (System.nanoTime() < deadline && endings.size < CACHE_SIZE) endings[key] = best
    return best
  }

  // 대규모 이웃 탐색(LNS). 삭제한 선택에 의존하던 후속 선택은 현재 합을 다시 보고 걸러낸다.
  private fun rebuild(base: List<Move>, weighted: Boolean, donor: List<Move> = emptyList()): Plan {
    val board = scratch
    for (r in board.indices) original[r].copyInto(board[r])
    val moves = ArrayList<Move>(base.size + 4)
    var score = 0
    if (base.isNotEmpty()) {
      val omit = random.nextInt(base.size)
      val probability = random.nextDouble() * 0.05
      val pivot = base[omit]
      val regional = strategy == Strategy.REGIONAL && random.nextBoolean()
      for ((i, move) in base.withIndex()) {
        if (apples - score <= ENDGAME) break
        if (i == omit) continue
        if (regional) {
          // 중심 좌표를 두 배로 표현해 반 칸 단위도 정수로 비교한다. 반경 두 칸의 제곱은 이 좌표계에서 16이다.
          val dx = move.left + move.right - pivot.left - pivot.right
          val dy = move.top + move.bottom - pivot.top - pivot.bottom
          if (dx * dx + dy * dy <= 16) continue
        } else if (random.nextDouble() < probability) continue
        if (board.sumIn(move) != 10) continue
        score += board.remove(move)
        moves.add(move)
      }
    }
    // 교차(Crossover). 다른 해에서 현재 합이 10인 선택만 가져와 두 순서를 결합한다.
    for (move in donor) {
      if (apples - score <= ENDGAME) break
      if (board.sumIn(move) == 10) {
        score += board.remove(move)
        moves.add(move)
      }
    }
    while (apples - score > ENDGAME) {
      findMoves(board, options)
      if (options.isEmpty()) return Plan(moves, score)
      if (strategy.anneal && !weighted && options.size > 1) {
        // 같은 판에서 뽑은 후보를 섞어 독립적인 선택을 묶어서 진행한다.
        options.shuffle(random)
        for (move in options) {
          if (board.sumIn(move) != 10) continue
          score += board.remove(move)
          moves.add(move)
          if (apples - score <= ENDGAME) break
        }
      } else {
        val move = choose(board, options, weighted)
        score += board.remove(move)
        moves.add(move)
      }
      if (System.nanoTime() >= deadline) return Plan(moves, score)
    }
    val tail = if (apples == score) EMPTY else endgame(board)
    moves.addAll(tail.moves)
    return Plan(moves, score + tail.score)
  }

  private data class Node(val board: Board, val plan: Plan, val moves: List<Move>, val priority: Int)

  // 빔 탐색(Beam Search). 이미 제거한 사과와 다음에 선택 가능한 서로 다른 사과를 함께 센다.
  private fun node(board: Board, plan: Plan): Node {
    val candidates = findMoves(board)
    val covered = BitSet()
    for (m in candidates) {
      for (r in m.top..m.bottom) for (c in m.left..m.right) {
        if (board[r][c] != 0) covered.set(r * cols + c)
      }
    }
    return Node(board, plan, candidates, 4 * plan.score + 3 * covered.cardinality() + candidates.size)
  }

  private fun beam(initial: Plan, until: Long): Plan {
    var best = initial
    var layer = listOf(node(original, EMPTY))
    while (layer.isNotEmpty()) {
      val seen = HashSet<BitSet>()
      val children = ArrayList<Node>()
      for (parent in layer) {
        val choices = parent.moves.toMutableList()
        repeat(minOf(BRANCHES_PER_NODE, choices.size)) {
          if (System.nanoTime() >= until) return best
          val move = choose(parent.board, choices, weighted = true)
          choices.remove(move)
          val board = parent.board.copyBoard()
          val score = parent.plan.score + board.remove(move)
          if (!seen.add(board.liveSet())) return@repeat
          if (score + board.upperBound(freq) <= best.score) return@repeat
          val path = parent.plan.moves + move
          if (apples - score <= ENDGAME) {
            val tail = endgame(board)
            if (score + tail.score > best.score) best = Plan(path + tail.moves, score + tail.score)
          } else {
            val child = node(board, Plan(path, score))
            if (score > best.score) best = child.plan
            if (child.moves.isNotEmpty()) children.add(child)
          }
        }
      }
      layer = children.sortedByDescending { it.priority }.take(BEAM_WIDTH)
    }
    return best
  }

  // 다중 시작 지역 탐색. 작업자마다 난수열과 이웃 채택 방식을 달리하며 최고 기록만 공유한다.
  fun search(shared: AtomicReference<Plan>, bound: Int) {
    val start = System.nanoTime()
    if (bound <= ENDGAME) {
      val result = endgame(original, bound)
      if (result.score > shared.get().score) shared.set(result)
      return
    }
    var current = rebuild(emptyList(), weighted = strategy != Strategy.UNIFORM)
    if (current.moves.isEmpty()) return
    if (strategy == Strategy.BEAM && current.score < bound) {
      current = beam(current, start + (deadline - start) / 5)
    }
    var localBest = current
    var stalled = 0
    var iteration = 0
    while (true) {
      if (current.score > shared.get().score) {
        shared.updateAndGet { if (current.score > it.score) current else it }
      }
      if (shared.get().score >= bound || System.nanoTime() >= deadline) return
      val restart = stalled >= RESTART_AFTER || (strategy.anneal && iteration % COOLING_STEPS == COOLING_STEPS - 1)
      val base = when {
        !restart -> current.moves
        random.nextBoolean() -> emptyList()
        // 균등 추출 경로는 독립적으로 유지해 다른 작업자들이 같은 해에 몰려도 다양성을 남긴다.
        strategy == Strategy.UNIFORM -> localBest.moves
        else -> shared.get().moves
      }
      val donor = when {
        strategy == Strategy.UNIFORM || random.nextInt(4) != 0 -> emptyList()
        random.nextBoolean() -> localBest.moves
        else -> shared.get().moves
      }
      val weighted = strategy != Strategy.UNIFORM && random.nextBoolean()
      val next = rebuild(base, weighted, if (base === donor) emptyList() else donor)
      if (next.score > localBest.score) localBest = next
      val loss = current.score - next.score
      stalled = if (restart || loss < 0) 0 else stalled + 1
      // 모의 담금질(Simulated Annealing). 주기적으로 다시 가열해 정체 구간을 벗어난다.
      val accept = when {
        restart || loss <= 0 -> true
        !strategy.anneal -> loss <= 2 && random.nextInt(25) == 0
        else -> {
          val temperature = 1.45 * (1.0 - (iteration % COOLING_STEPS).toDouble() / COOLING_STEPS) + 0.15
          random.nextDouble() < exp(-loss / temperature)
        }
      }
      if (accept) current = next
      iteration++
    }
  }
}

private fun solve(board: Board, millis: Long): Plan {
  val deadline = System.nanoTime() + millis * 1_000_000
  val first = Solver(board, Strategy.UNIFORM, deadline)
  val initial = first.initial()
  val bound = board.upperBound()
  if (initial.moves.isEmpty() || initial.score >= bound || System.nanoTime() >= deadline) return initial
  val best = AtomicReference(initial)
  val workers = if (bound <= ENDGAME || millis < 100) {
    1
  } else {
    minOf(Strategy.entries.size, Runtime.getRuntime().availableProcessors())
  }
  if (workers == 1) {
    first.search(best, bound)
  } else {
    val pool = Executors.newFixedThreadPool(workers)
    try {
      val tasks = (0 until workers).map { id ->
        pool.submit {
          val solver = if (id == 0) first else Solver(board, Strategy.entries[id], deadline)
          solver.search(best, bound)
        }
      }
      tasks.forEach { it.get() }
    } finally {
      pool.shutdown()
    }
  }
  return best.get()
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
 * 목표는 150점이다. 목표를 달성해도 점수 상한에 도달하거나 탐색이 끝날 때까지 더 좋은 순서를 찾는다.
 * **출력 순서대로 선택하면 매번 합이 10이 됨을 검증한다. 최적해나 150점 달성은 보장하지 않는다.**
 *
 * ## 탐색 흐름
 *
 * 1. `readBoard`가 입력을 검증하고 `initial`이 가중 무작위 선택으로 첫 경로를 만든다.
 * 2. `solve`가 원본에서 점수 상한을 구한다. 첫 수가 없거나 첫 경로가 상한에 도달했거나
 *    시간이 소진됐으면 첫 경로를 그대로 사용한다.
 * 3. 탐색을 계속할 때 상한이 20점 이하이면 원본에서 동적 계획법을 실행한다.
 *    상한이 더 크면 여러 경로를 개선하고, 각 경로에서 사과가 20개 이하로 줄면 후반부를 다시 푼다.
 * 4. `printVerified`가 최고 기록을 원본에서 재생해 점수와 모든 드래그를 검증한 뒤 좌표를 출력한다.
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
 * 임시 공간 `O(R + C + K)`가 든다. 512칸 이하인 판에서는 같은 직사각형 객체를 재사용하려고
 * 작업자별로 별도의 좌표 캐시도 둔다. 캐시에는 좌표만 담고 합은 현재 격자에서 계산한다.
 *
 * ## 2. 첫 순서와 가중 무작위 선택
 *
 * `initial`은 원본의 복사본에서 한 수를 둘 때마다 후보를 새로 구한다. 처음 사과가 20개를
 * 초과하면 매 선택 직후 시간을 검사하고, 20개 이하이면 더 고를 수 없을 때까지 진행한다.
 * 후속 탐색을 마치지 못해도 이미 검증 가능한 경로가 남는다.
 *
 * **가중 저수지 샘플링(Weighted Reservoir Sampling)** 으로 각 직사각형 안에 남은 사과가
 * n개이면 가중치 n²을 부여한다. 후보를 하나씩 읽으면서 지금까지의 가중치 합을 W라고 할 때
 * 이번 후보로 교체할 확률은 n²/W다. 모든 후보를 읽고 나면 각 후보가 자신의 가중치에 비례해
 * 선택된다. 2개짜리와 3개짜리만 있다면 각각 4/13과 9/13의 확률을 갖는다.
 * 적게 지우는 첫 수가 유리한 경우도 있으므로 이후의 지역 탐색에서는 균등 추출도 사용한다.
 *
 * ## 3. 분기 한정법(Branch and Bound)
 *
 * `upperBound`는 위치 제약을 무시하더라도 반드시 남는 사과 수의 하한을 구한다.
 * 현재 사과 수에서 이 하한을 뺀 값이 앞으로 얻을 수 있는 점수의 상한이다.
 *
 * - 지운 숫자의 합은 항상 10의 배수이므로 남은 합이 10의 배수가 아니면 전부 지울 수 없다.
 * - 9 하나에는 반드시 1이 하나 필요하다. 8 이상인 사과마다 2 이하인 사과가 적어도
 *   하나씩 필요하다. 이 원리를 7과 6까지 적용해 짝이 부족한 수만큼은 남겨야 한다.
 * - 합이 10인 두 개짜리 쌍을 서로 겹치지 않게 만들 수 있는 최대 개수를 P라고 한다.
 *   1과 9, 2와 8, 3과 7, 4와 6의 빈도 중 각각 작은 쪽을 더하고 5의 개수를 2로 나눈
 *   몫을 더하면 P다. 나머지 그룹에는 사과가 적어도 세 개씩 필요하다.
 * - 최대 k개를 지울 수 있다면 그룹 수 g는 `2g ≤ k`와 `3g - P ≤ k`를 모두 만족한다.
 *   따라서 지울 수 있는 숫자의 합도 최대 그룹 수의 10배로 제한된다. 남아야 할 합을
 *   사과 하나의 최댓값 9로 나누고 올림해 반드시 남는 개수를 보강한다. 이 계산으로 k가
 *   줄면 같은 계산을 반복한다.
 *
 * 예를 들어 9 세 개와 1 한 개가 남았다면 적어도 9 두 개는 남아야 하므로 최대 2점이다.
 * 한 수를 둔 점수에 다음 상태의 상한을 더해도 이미 찾은 점수를 넘을 수 없으면 그 분기를
 * 생략한다. 전체 상한에 도달한 경우에도 탐색을 일찍 끝낼 수 있다.
 *
 * ## 4. 후반부의 비트마스크 동적 계획법(Bitmask DP)
 *
 * 원본에서는 **점수 상한**, 빔 탐색과 경로 재구성 중에는 **남은 사과 수**로 전환 시점을 정한다.
 * 예를 들어 9가 22개, 1이 10개라면 사과는 32개지만 최대 10쌍만 지울 수 있다.
 * 따라서 첫 경로가 20점에 미달하고 시간이 남았다면 원본부터 `endgame`으로 탐색한다.
 *
 * 원본 격자의 각 칸을 `BitSet`의 한 비트에 대응시킨다. 사과가 움직이지 않으므로 같은 칸들이
 * 남았다면 각 칸의 숫자와 이후 가능한 선택이 모두 같다. 현재 상태 S에서 얻을 수 있는
 * 최대 추가 점수를 F(S)라 하면, 수 m을 적용한 뒤의 상태를 S'라 할 때 다음 점화식이 성립한다.
 *
 * ```text
 * F(S) = 0                                       가능한 수가 없을 때
 * F(S) = max(이번에 지운 사과 수 + F(S'))         모든 가능한 수 m에 대해
 * ```
 *
 * 깊이 우선 탐색(DFS)으로 각 분기를 평가하고 계산을 마친 상태의 점수와 순서를 함께
 * 기억한다. 서로 다른 앞부분에서 같은 상태에 도달해도 뒷부분을 재사용할 수 있다.
 * 시간 제한으로 계산이 중단된 상태는 저장하지 않는다. 작업자별로 최대 16,384개 상태를
 * 저장하며, 캐시가 가득 차면 다음 후반 탐색을 시작할 때 비운다.
 *
 * 한 수에 최소 두 개를 지운다. 다음 상태의 상한은 부모 상한에서 방금 지운 개수를 뺀 값보다
 * 클 수 없으므로 20점 이하에서 시작한 재귀의 깊이는 최대 10이다. 같은 깊이의 형제 분기는
 * 격자와 후보 목록을 재사용하되 재귀 호출 중인 부모의 격자와 목록은 보존한다.
 *
 * 이 계산을 끝까지 마치면 해당 상태에서의 최적 순서를 얻는다. 앞부분을 휴리스틱으로
 * 선택했다면 그 앞부분까지 포함한 전체 경로가 최적인지는 알 수 없다.
 *
 * ## 5. 빔 탐색(Beam Search)
 *
 * `BEAM` 작업자는 지역 탐색에 앞서 원본부터 여러 경로를 비교한다. 작업자 시작 시점에
 * 남은 시간의 1/5을 빔 확장에 배정한다. 먼저 만든 경로를 점수 비교 기준으로 유지하므로
 * 빔 탐색이 그 기록을 넘지 못해도 기존 경로에서 지역 탐색을 시작할 수 있다.
 *
 * `beam`은 드래그 횟수가 같은 경로끼리 비교한다. 각 경로에서 최대 6개 후보를
 * 가중치에 따라 중복 없이 뽑고, 한 단계에서 같은 격자가 만들어지면 한 번만 평가한다.
 * 상한으로 가지치기한 뒤 아래 우선순위가 높은 경로를 최대 12개 남긴다.
 *
 * ```text
 * 우선순위 = 4 × 누적 점수 + 3 × 다음 후보들의 합집합에 속한 사과 수 + 다음 후보 수
 * ```
 *
 * 이 값은 후보가 많이 열리는 수를 찾는 경험적 기준이다. 서로 겹치는 후보를 실제로
 * 모두 지울 수 있다는 뜻은 아니다. 최고 기록은 실제로 지운 사과 수로만 갱신한다.
 *
 * ## 6. 대규모 이웃 탐색(Large Neighborhood Search)과 교차(Crossover)
 *
 * `rebuild`는 좋은 경로를 통째로 버리지 않고 일부를 다시 만든다.
 *
 * 1. **파괴** — 한 선택을 무작위로 빼고 다른 선택도 이번 반복에서 정한 0% 이상 5% 미만의
 *    확률로 생략한다. 구역 단위로 바꿀 때는 뽑힌 직사각형의 중심에서 거리가 두 칸 이내인
 *    선택들을 함께 뺀다.
 * 2. **재생** — 원본에서 남은 순서를 다시 따른다. 먼저 지워야 할 사과가 남아 있을 수 있으므로
 *    매번 `sumIn`으로 현재 합이 정확히 10인 선택만 적용한다.
 * 3. **교차** — `UNIFORM`을 제외한 작업자는 각 반복에서 1/4 확률로 교차를 시도한다.
 *    자신과 전체 작업자의 최고 경로 중 하나를 같은 확률로 뽑는다. 재구성 중인 목록과 같은
 *    객체이면 건너뛰고, 다른 목록이면 현재 격자에서 여전히 합이 10인 선택만 순서대로 가져온다.
 * 4. **복구** — 현재 격자에서 후보를 새로 찾아 경로를 완성한다. 여러 선택을 한꺼번에
 *    검토할 때도 앞선 제거에 따라 무효가 된 직사각형은 건너뛴다.
 *
 * ## 7. 병렬 다중 시작 지역 탐색과 모의 담금질
 *
 * 점수 상한이 20 이하이거나 시간 설정이 100ms 미만이면 한 작업자만 사용한다. 그 외에는
 * JVM이 보고한 사용 가능 프로세서 수에 따라 아래 순서로 최대 네 작업자가 참여한다.
 * 각 작업자는 원본을 읽기만 하고 격자, 난수 생성기, 캐시를 따로 관리한다.
 *
 * - `UNIFORM`은 균등하게 후보를 뽑는다. 다른 경로를 가져오지 않아 독립적인 탐색을 유지한다.
 * - `BEAM`은 빔 탐색으로 시작 경로를 개선한 뒤 매 반복에서 가중 추출과 균등 추출 중 하나를
 *   같은 확률로 고른다.
 * - `ANNEAL`은 모의 담금질을 사용한다. 균등 추출 시 후보를 섞고 유효한 수를 차례로 적용한다.
 * - `REGIONAL`은 모의 담금질에 구역 단위 파괴를 결합한다. 기존 경로를 바꿀 때 절반의 확률로
 *   서로 가까운 선택들을 함께 빼고 나머지 경우에는 위치와 무관하게 뺀다.
 *
 * 평소에는 동점 이상인 경로를 받아들인다. 균등 추출과 빔 탐색 작업자는 1~2점 손해도
 * 1/25 확률로 허용한다. 나머지는 **모의 담금질(Simulated Annealing)** 로 손해가 L일 때
 * `exp(-L/T)` 확률로 새 경로를 받아들인다. 온도 T를 3,000회 주기로 약 1.6에서 0.15까지
 * 낮춰 초반에는 넓게 탐색하고 후반에는 개선된 경로에 집중한다.
 *
 * 현재 점수를 넘는 제안이 1,200회 연속 없거나 모의 담금질의 냉각 주기가 끝나면 재시작한다.
 * 같은 확률로 빈 경로 또는 최고 경로를 재구성의 출발점으로 정하고 결과를 무조건 채택한다.
 * 이때 `UNIFORM`은 자신의 최고 경로를 쓰고 나머지 작업자는 전체 최고 경로를 쓴다.
 * `AtomicReference`에 보관한 전체 최고 기록은 더 높은 점수를 찾은 경우에만 교체한다.
 *
 * 난수 시드는 작업자별로 고정한다. 실행 시간과 작업자 간 결과 공유 시점에 따라 같은 격자에서도
 * 다른 결과가 나올 수 있다. 시간 설정은 탐색 예산이며 초기화와 마지막 검증까지 포함한
 * 실제 실행 시간은 설정값을 넘을 수 있다.
 *
 * ## 8. 출력 전 순서 검증
 *
 * `printVerified`는 원본 격자를 다시 복사해 첫 선택부터 재생한다. 매번 직사각형 안의
 * 모든 칸을 순회하며 지우기 직전의 숫자를 더하고, 0이 아닌 칸만 점수에 넣은 뒤 0으로 바꾼다.
 * 따라서 각 단계가 끝나면 복사본에는 그때까지 선택한 직사각형 밖의 사과만 남는다.
 * 모든 단계에서 합이 10이고 다시 센 점수가 탐색 기록과 일치해야 첫 좌표를 출력한다.
 * 검증이 실패하면 중간까지의 좌표도 출력하지 않는다.
 *
 * @param args 선택적인 첫 인자 `--ms=밀리초`(기본 2500, 허용 범위 1~3600000),
 *   선택적인 행 수와 열 수 두 인자, 줄바꿈을 포함한 격자 문자열 순으로 전달한다.
 *   격자를 행별 문자열 인자로 나눠 전달할 수도 있다. 인자가 없거나 시간 옵션만 있으면
 *   표준 입력에서 빈 줄이나 입력 끝까지 읽는다.
 *   잘못된 입력은 표준 오류에 사유를 쓰고 종료 코드 1로 종료한다.
 */
fun main(args: Array<String>) {
  try {
    val budget = args.firstOrNull()?.takeIf { it.startsWith("--ms=") }
    val millis = budget?.let { it.substringAfter('=').toLongOrNull() ?: -1L } ?: 2500L
    require(millis in 1..3_600_000L) { "--ms에는 1~3600000 사이의 밀리초를 입력하세요." }
    val board = readBoard(if (budget == null) args.toList() else args.drop(1))
    printVerified(board, solve(board, millis))
  } catch (e: IllegalArgumentException) {
    System.err.println("입력 오류: ${e.message}")
    exitProcess(1)
  }
}
