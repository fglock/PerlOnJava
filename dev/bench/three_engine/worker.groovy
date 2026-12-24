import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def kind = args[0]
if (!(kind in ['numeric', 'closure', 'method', 'string', 'regex', 'eval-string'])) {
    System.err.println("unknown workload: ${kind}")
    System.exit(2)
}
def captured = 17
def closure = { captured + 1 }
class BenchObject {
    long x = 0
    long y = 0
    void reset() { x = 0; y = 0 }
    long tick() { x++; y++; x + y }
}
def object = new BenchObject()
def pattern = ~/alpha-(\d{4})/
long evalId = 0
System.out.withWriter('UTF-8') { out ->
    System.in.withReader('UTF-8') { reader ->
        reader.eachLine { line ->
            def seconds = new JsonSlurper().parseText(line).seconds as double
            long started = System.nanoTime()
            long deadline = started + (long)(seconds * 1_000_000_000d)
            long operations = 0
            long sink = 0
            long x = 0
            object.reset()
            // Always complete one batch so the first discarded warmup can absorb
            // lazy class loading even when it consumes the requested window.
            do {
                for (int i = 0; i < 1000; i++) {
                    switch (kind) {
                        case 'numeric': x++; sink += x; break
                        case 'closure': sink += closure(); break
                        case 'method': sink += object.tick(); break
                        case 'string':
                            def value = 'alpha-1234-beta'
                            sink += ('ALPHA' + value.substring(6, 10).reverse()).length()
                            break
                        case 'regex':
                            def match = pattern.matcher('alpha-1234-beta')
                            if (match.find()) sink += match.group(1).toInteger()
                            break
                        case 'eval-string':
                            evalId++
                            sink += Eval.me("1 + ${evalId} - ${evalId}") as long
                            break
                    }
                }
                operations += 1000
            } while (System.nanoTime() < deadline)
            out.println(JsonOutput.toJson([operations: operations, checksum: sink.toString(),
                elapsed: (System.nanoTime() - started) / 1_000_000_000d]))
            out.flush()
        }
    }
}
