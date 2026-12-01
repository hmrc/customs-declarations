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

import uk.gov.hmrc.customs.declaration.model.filetransmission.{FileTransmissionFailureNotification, FileTransmissionNotification, FileTransmissionSuccessNotification}
import uk.gov.hmrc.customs.declaration.model.transmission.TransmissionRequestEnvelope
import uk.gov.hmrc.customs.declaration.model.upscan.{BatchId, FileReference}
import uk.gov.hmrc.customs.declaration.services.filetransmission.FileTransmissionCallbackToXmlNotification
import uk.gov.hmrc.customs.declaration.services.upscan.FileUploadNotificationService
import uk.gov.hmrc.http.HeaderCarrier

import java.util.UUID
import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}

class FileTransmissionNotificationSender @Inject()(
  notificationService      : FileUploadNotificationService,
  callbackToXmlNotification: FileTransmissionCallbackToXmlNotification
)(using ExecutionContext) extends CallbackSender {

  override def sendSuccessfulCallback(item: TransmissionRequestEnvelope)(using hc: HeaderCarrier): Future[Unit] = {
    val notification: FileTransmissionNotification = FileTransmissionSuccessNotification(
      fileReference = FileReference(UUID.fromString(item.request.file.reference)),
      batchId       = BatchId(UUID.fromString(item.request.batch.id))
    )
    notificationService.sendMessage[FileTransmissionNotification](
      notification, notification.fileReference, item.csId
    )(callbackToXmlNotification, hc)
  }

  override def sendFailedCallback(item: TransmissionRequestEnvelope, reason: String)(using hc: HeaderCarrier): Future[Unit] = {
    val notification: FileTransmissionNotification = FileTransmissionFailureNotification(
      fileReference = FileReference(UUID.fromString(item.request.file.reference)),
      batchId       = BatchId(UUID.fromString(item.request.batch.id)),
      errorDetails  = reason
    )
    notificationService.sendMessage[FileTransmissionNotification](
      notification, notification.fileReference, item.csId
    )(callbackToXmlNotification, hc)
  }
}
