package org.zooway.smoke

import org.springframework.boot.SpringApplication
import kotlin.system.exitProcess

/** Closing the test's stdin pipe starts orderly JVM shutdown, including Spring and logging hooks. */
fun main(args: Array<String>) {
    SpringApplication.run(Class.forName(args.single()))
    System.`in`.read()
    exitProcess(0)
}
