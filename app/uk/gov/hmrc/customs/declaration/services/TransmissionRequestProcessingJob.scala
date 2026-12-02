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

package uk.gov.hmrc.customs.declaration.services

import play.api.Logger
import uk.gov.hmrc.customs.declaration.connectors.dec64.{MdgConnector, MdgRequestError, MdgRequestFatalError, MdgRequestSuccessful}
import uk.gov.hmrc.customs.declaration.model.transmission.{TransmissionOutcome, TransmissionRequestEnvelope}
import uk.gov.hmrc.customs.declaration.services.queue.*
import uk.gov.hmrc.http.HeaderCarrier

import java.time.{Clock, Instant}
import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}

class TransmissionRequestProcessingJob @Inject()(
  mdgConnector  : MdgConnector,
  callbackSender: CallbackSender,
  clock         : Clock
)(using
  ExecutionContext
) extends QueueJob {

  private val logger = Logger(getClass)

  override def process(
    item         : TransmissionRequestEnvelope,
    nextRetryTime: Instant,
    timeToGiveUp : Instant
  ): Future[ProcessingResult] = {
    given HeaderCarrier = HeaderCarrier()
    val now = clock.instant()

    item.outcome match {
      case Some(TransmissionOutcome.Success) =>
        sendSuccessfulCallbackAndComplete(item)

      case Some(TransmissionOutcome.Failure(reason)) =>
        sendFailedCallbackAndGiveUp(item, reason)

      case None =>
        if (now.isAfter(timeToGiveUp)) {
          val error = s"Delivery window expired at [$timeToGiveUp]"
          logDeliveryWindowExpired(item, timeToGiveUp)
          sendFailedCallbackAndGiveUp(item, error)
        } else
          mdgConnector.requestTransmission(item.request).flatMap {
            case MdgRequestSuccessful =>
              sendSuccessfulCallbackAndComplete(item)

            case MdgRequestFatalError(error) =>
              sendFailedCallbackAndGiveUp(item, error)

            case MdgRequestError(error) =>
              if (nextRetryTime.isBefore(timeToGiveUp))
                Future.successful(ProcessingFailed(error))
              else
                sendFailedCallbackAndGiveUp(item, error)
          }
    }
  }

  private def sendSuccessfulCallbackAndComplete(
    item: TransmissionRequestEnvelope
  )(using HeaderCarrier): Future[ProcessingResult] =
    callbackSender.sendSuccessfulCallback(item)
      .map(_ => ProcessingSuccessful)
      .recover { case e => ProcessingSuccessfulNotificationFailed(s"Notification failed: ${e.getMessage}") }

  private def sendFailedCallbackAndGiveUp(
    item : TransmissionRequestEnvelope,
    error: String
  )(using HeaderCarrier): Future[ProcessingResult] =
    callbackSender.sendFailedCallback(item, error)
      .map(_ => ProcessingFailedDoNotRetry(error))
      .recover { case e => ProcessingFailedNotificationFailed(error, s"Notification failed: ${e.getMessage}") }

  private def logDeliveryWindowExpired(
    envelope    : TransmissionRequestEnvelope,
    timeToGiveUp: Instant
  ): Unit =
    logger.warn(
      s"""Delivery window expired for file reference: [${envelope.request.file.reference}] at [$timeToGiveUp]; not sending to MDG.
         | Previous failed delivery attempts were: [${envelope.deliveryAttempts.mkString(",")}].""".stripMargin
    )
}
