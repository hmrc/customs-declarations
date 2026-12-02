/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package unit.services

import org.mockito.ArgumentMatchers.{any, eq => eqTo}
import org.mockito.Mockito.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatestplus.mockito.MockitoSugar
import play.api.test.Helpers.{await, defaultAwaitTimeout}
import uk.gov.hmrc.customs.declaration.connectors.dec64.{MdgConnector, MdgRequestError, MdgRequestFatalError, MdgRequestResult, MdgRequestSuccessful}
import uk.gov.hmrc.customs.declaration.model.transmission.{FailedDeliveryAttempt, TransmissionOutcome, TransmissionRequest, TransmissionRequestEnvelope}
import uk.gov.hmrc.customs.declaration.services.{CallbackSender, TransmissionRequestProcessingJob}
import uk.gov.hmrc.customs.declaration.services.queue.{ProcessingFailed, ProcessingFailedDoNotRetry, ProcessingFailedNotificationFailed, ProcessingSuccessful, ProcessingSuccessfulNotificationFailed}
import uk.gov.hmrc.http.HeaderCarrier
import util.ApiSubscriptionFieldsTestData.subscriptionFieldsId
import util.TransmissionRequestTestData.TransmissionRequestOne

import java.time.{Clock, Instant, ZoneOffset}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class TransmissionRequestProcessingJobSpec extends AnyWordSpecLike with Matchers with MockitoSugar {

  private val now = Instant.parse("2026-01-01T10:00:00Z")
  private val clock = Clock.fixed(now, ZoneOffset.UTC)

  private val envelope = TransmissionRequestEnvelope(
    request          = TransmissionRequestOne,
    serviceName      = "customs-declarations",
    csId             = subscriptionFieldsId,
    deliveryAttempts = Seq(FailedDeliveryAttempt(now.minusSeconds(60), "earlier failure"))
  )

  private val inFuture = now.plusSeconds(3600)
  private val inPast   = now.minusSeconds(3600)

  trait SetUp {
    val mockMdgConnector  : MdgConnector   = mock[MdgConnector]
    val mockCallbackSender: CallbackSender = mock[CallbackSender]
    val job = new TransmissionRequestProcessingJob(mockMdgConnector, mockCallbackSender, clock)

    def mdgReturns(result: MdgRequestResult): Unit =
      when(mockMdgConnector.requestTransmission(any[TransmissionRequest])(using any[HeaderCarrier]))
        .thenReturn(Future.successful(result))

    def successfulCallbackSucceeds(): Unit =
      when(mockCallbackSender.sendSuccessfulCallback(any[TransmissionRequestEnvelope])(using any[HeaderCarrier]))
        .thenReturn(Future.successful(()))

    def failedCallbackSucceeds(): Unit =
      when(mockCallbackSender.sendFailedCallback(any[TransmissionRequestEnvelope], any[String])(using any[HeaderCarrier]))
        .thenReturn(Future.successful(()))

    def successfulCallbackFails(error: Throwable): Unit =
      when(mockCallbackSender.sendSuccessfulCallback(any[TransmissionRequestEnvelope])(using any[HeaderCarrier]))
        .thenReturn(Future.failed(error))

    def failedCallbackFails(error: Throwable): Unit =
      when(mockCallbackSender.sendFailedCallback(any[TransmissionRequestEnvelope], any[String])(using any[HeaderCarrier]))
        .thenReturn(Future.failed(error))
  }

  "TransmissionRequestProcessingJob" should {

    "return ProcessingSuccessful when MDG accepts the request" in new SetUp {
      mdgReturns(MdgRequestSuccessful)
      successfulCallbackSucceeds()

      await(job.process(envelope, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingSuccessful)
      verify(mockMdgConnector).requestTransmission(any[TransmissionRequest])(using any[HeaderCarrier])
      verify(mockCallbackSender).sendSuccessfulCallback(eqTo(envelope))(using any[HeaderCarrier])
    }

    "return ProcessingFailedDoNotRetry when MDG returns a fatal error" in new SetUp {
      mdgReturns(MdgRequestFatalError("bad request"))
      failedCallbackSucceeds()

      await(job.process(envelope, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingFailedDoNotRetry("bad request"))
      verify(mockCallbackSender).sendFailedCallback(eqTo(envelope), eqTo("bad request"))(using any[HeaderCarrier])
    }

    "return ProcessingFailed when MDG returns a retryable error and next retry is before the give up time" in new SetUp {
      mdgReturns(MdgRequestError("server error"))

      await(job.process(envelope, nextRetryTime = now.plusSeconds(60), timeToGiveUp = inFuture)).shouldBe(ProcessingFailed("server error"))
      verifyNoInteractions(mockCallbackSender)
    }

    "return ProcessingFailedDoNotRetry when MDG returns a retryable error and next retry is after the give up time" in new SetUp {
      mdgReturns(MdgRequestError("server error"))
      failedCallbackSucceeds()

      await(job.process(envelope, nextRetryTime = inFuture.plusSeconds(60), timeToGiveUp = inFuture)).shouldBe(ProcessingFailedDoNotRetry("server error"))
      verify(mockCallbackSender).sendFailedCallback(eqTo(envelope), eqTo("server error"))(using any[HeaderCarrier])
    }

    "return ProcessingSuccessfulNotificationFailed when MDG accepts the request but the success notification fails" in new SetUp {
      mdgReturns(MdgRequestSuccessful)
      successfulCallbackFails(RuntimeException("notification down"))

      await(job.process(envelope, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingSuccessfulNotificationFailed("Notification failed: notification down"))
    }

    "return ProcessingFailedNotificationFailed when MDG returns a fatal error but the failure notification fails" in new SetUp {
      mdgReturns(MdgRequestFatalError("bad request"))
      failedCallbackFails(RuntimeException("notification down"))

      await(job.process(envelope, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingFailedNotificationFailed("bad request", "Notification failed: notification down"))
    }

    "skip MDG and retry the success notification when outcome is already Success" in new SetUp {
      successfulCallbackSucceeds()
      val envelopeWithOutcome = envelope.copy(outcome = Some(TransmissionOutcome.Success))

      await(job.process(envelopeWithOutcome, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingSuccessful)
      verifyNoInteractions(mockMdgConnector)
      verify(mockCallbackSender).sendSuccessfulCallback(eqTo(envelopeWithOutcome))(using any[HeaderCarrier])
    }

    "skip MDG and retry the failure notification when outcome is already Failure" in new SetUp {
      failedCallbackSucceeds()
      val envelopeWithOutcome = envelope.copy(outcome = Some(TransmissionOutcome.Failure("mdg error")))

      await(job.process(envelopeWithOutcome, nextRetryTime = now, timeToGiveUp = inFuture)).shouldBe(ProcessingFailedDoNotRetry("mdg error"))
      verifyNoInteractions(mockMdgConnector)
      verify(mockCallbackSender).sendFailedCallback(eqTo(envelopeWithOutcome), eqTo("mdg error"))(using any[HeaderCarrier])
    }

    "return ProcessingFailedDoNotRetry without calling MDG when the delivery window has already expired" in new SetUp {
      failedCallbackSucceeds()

      await(job.process(envelope, nextRetryTime = now.plusSeconds(60), timeToGiveUp = inPast))
        .shouldBe(ProcessingFailedDoNotRetry(s"Delivery window expired at [$inPast]"))
      verifyNoInteractions(mockMdgConnector)
      verify(mockCallbackSender).sendFailedCallback(eqTo(envelope), eqTo(s"Delivery window expired at [$inPast]"))(using any[HeaderCarrier])
    }
  }
}
