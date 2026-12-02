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
import uk.gov.hmrc.customs.declaration.model.filetransmission.{FileTransmissionFailureNotification, FileTransmissionNotification, FileTransmissionSuccessNotification}
import uk.gov.hmrc.customs.declaration.model.transmission.TransmissionRequestEnvelope
import uk.gov.hmrc.customs.declaration.model.SubscriptionFieldsId
import uk.gov.hmrc.customs.declaration.model.upscan.FileReference
import uk.gov.hmrc.customs.declaration.services.FileTransmissionNotificationSender
import uk.gov.hmrc.customs.declaration.services.filetransmission.FileTransmissionCallbackToXmlNotification
import uk.gov.hmrc.customs.declaration.services.upscan.{CallbackToXmlNotification, FileUploadNotificationService}
import uk.gov.hmrc.http.HeaderCarrier
import util.ApiSubscriptionFieldsTestData.subscriptionFieldsId
import util.TestData.{BatchIdOne, FileReferenceOne}
import util.TransmissionRequestTestData.TransmissionRequestOne

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class FileTransmissionNotificationSenderSpec extends AnyWordSpecLike with Matchers with MockitoSugar {

  private val envelope = TransmissionRequestEnvelope(
    request     = TransmissionRequestOne,
    serviceName = "customs-declarations",
    csId        = subscriptionFieldsId
  )

  trait SetUp {
    given HeaderCarrier = HeaderCarrier()

    val mockNotificationService: FileUploadNotificationService        = mock[FileUploadNotificationService]
    val callbackToXml          : FileTransmissionCallbackToXmlNotification = new FileTransmissionCallbackToXmlNotification
    val sender = new FileTransmissionNotificationSender(mockNotificationService, callbackToXml)

    when(mockNotificationService.sendMessage[FileTransmissionNotification](
      any[FileTransmissionNotification], any[FileReference], any[SubscriptionFieldsId]
    )(any[CallbackToXmlNotification[FileTransmissionNotification]], any[HeaderCarrier]))
      .thenReturn(Future.successful(()))
  }

  "FileTransmissionNotificationSender" should {

    "send a success notification with the correct file reference and batch id" in new SetUp {
      val expectedNotification = FileTransmissionSuccessNotification(
        fileReference = FileReferenceOne,
        batchId       = BatchIdOne
      )

      await(sender.sendSuccessfulCallback(envelope))

      verify(mockNotificationService).sendMessage(
        eqTo(expectedNotification),
        any[FileReference](),
        any[SubscriptionFieldsId]()
      )(any[CallbackToXmlNotification[FileTransmissionNotification]], any[HeaderCarrier])
    }

    "send a failure notification with the correct file reference, batch id and error details" in new SetUp {
      val expectedNotification = FileTransmissionFailureNotification(
        fileReference = FileReferenceOne,
        batchId       = BatchIdOne,
        errorDetails  = "MDG returned 400"
      )

      await(sender.sendFailedCallback(envelope, "MDG returned 400"))

      verify(mockNotificationService).sendMessage(
        eqTo(expectedNotification),
        any[FileReference](),
        any[SubscriptionFieldsId]()
      )(any[CallbackToXmlNotification[FileTransmissionNotification]], any[HeaderCarrier])
    }
  }
}
