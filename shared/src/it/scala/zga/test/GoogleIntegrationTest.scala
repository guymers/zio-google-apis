package zga.test

import io.netty.channel.ChannelFactory
import io.netty.channel.EventLoopGroup
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.SocketChannel
import zio.Chunk
import zio.Scope
import zio.ZIO
import zio.ZLayer
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpec

import java.util.concurrent.TimeUnit

abstract class GoogleIntegrationTest extends ZIOSpec[GoogleIntegrationTest.Env] {

  override def bootstrap = GoogleIntegrationTest.layer

  override val aspects = super.aspects ++ Chunk(
    TestAspect.timeout(60.seconds),
    TestAspect.withLiveEnvironment,
    GoogleTestEnvironment.available,
  )
}
object GoogleIntegrationTest {

  type Env = EventLoopGroup & ChannelFactory[SocketChannel]

  private val DefaultNumThreads = 0 // num procs * 2

  private def createEventLoopGroup(numThreads: Int): ZIO[Scope, Nothing, EventLoopGroup] = {
    ZIO.acquireRelease(
      ZIO.succeed {
        val factory = NioIoHandler.newFactory()
        new MultiThreadIoEventLoopGroup(numThreads, factory)
      },
    ) { group =>
      ZIO.attemptBlocking(group.shutdownGracefully(0, 15, TimeUnit.SECONDS).syncUninterruptibly()).ignore
    }
  }

  class SocketChannelFactory extends ChannelFactory[SocketChannel] {
    override def newChannel() = new io.netty.channel.socket.nio.NioSocketChannel()
  }
  object SocketChannelFactory {
    val layer = ZLayer.succeed(new SocketChannelFactory)
  }

  val layer = ZLayer.make[Env](
    ZLayer.scoped(createEventLoopGroup(DefaultNumThreads)),
    SocketChannelFactory.layer,
  )
}
