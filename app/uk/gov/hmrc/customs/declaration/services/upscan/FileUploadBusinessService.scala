/*
 * Copyright 2024 HM Revenue & Customs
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

package uk.gov.hmrc.customs.declaration.services.upscan

import play.api.mvc.Result
import uk.gov.hmrc.customs.declaration.connectors.ApiSubscriptionFieldsConnector
import uk.gov.hmrc.customs.declaration.connectors.upscan.UpscanInitiateConnector
import uk.gov.hmrc.customs.declaration.controllers.ErrorResponse
import uk.gov.hmrc.customs.declaration.logging.DeclarationsLogger
import uk.gov.hmrc.customs.declaration.model.*
import uk.gov.hmrc.customs.declaration.model.actionbuilders.ActionBuilderModelHelper.*
import uk.gov.hmrc.customs.declaration.model.actionbuilders.{FileUploadFile, ValidatedFileUploadPayloadRequest}
import uk.gov.hmrc.customs.declaration.model.upscan.{BatchFile, BatchId, FileReference, FileUploadJourneyId, FileUploadMetadata}
import uk.gov.hmrc.customs.declaration.repo.FileUploadMetadataRepo
import uk.gov.hmrc.customs.declaration.services.{DateTimeService, DeclarationsConfigService, UuidService}
import uk.gov.hmrc.http.HeaderCarrier

import java.net.{URL, URLEncoder}
import java.util.UUID
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import scala.xml.*

@Singleton
class FileUploadBusinessService @Inject()(upscanInitiateConnector: UpscanInitiateConnector,
                                          fileUploadMetadataRepo: FileUploadMetadataRepo,
                                          uuidService: UuidService,
                                          dateTimeService: DateTimeService,
                                          logger: DeclarationsLogger,
                                          apiSubFieldsConnector: ApiSubscriptionFieldsConnector,
                                          config: DeclarationsConfigService)
                                         (implicit ec: ExecutionContext) {

  private val apiContextEncoded = URLEncoder.encode("customs/declarations", "UTF-8")

  def send[A](implicit validatedRequest: ValidatedFileUploadPayloadRequest[A],
              hc: HeaderCarrier): Future[Either[Result, NodeSeq]] = {

    futureApiSubFieldsId(validatedRequest.clientId).flatMap {
      case Right(sfId) =>
        backendCalls(sfId).flatMap { fileDetails =>
          persist(fileDetails, sfId).map {
            case true =>
              val responseBody = serialize(fileDetails)
              logger.debug(s"response body to be returned=\n$responseBody")
              Right(responseBody)
            case false => Left(ErrorResponse.ErrorInternalServerError.XmlResult.withConversationId)
          }
        }.recover {
          case NonFatal(e) =>
            logger.error(s"Upscan initiate call failed: ${e.getMessage}", e)
            Left(ErrorResponse.ErrorInternalServerError.XmlResult.withConversationId)
        }
      case Left(result) =>
        Future.successful(Left(result))
    }
  }

  private def futureApiSubFieldsId[A](c: ClientId)
                                     (implicit validatedRequest: ValidatedFileUploadPayloadRequest[A],
                                      hc: HeaderCarrier): Future[Either[Result, SubscriptionFieldsId]] = {
    (apiSubFieldsConnector.getSubscriptionFields(ApiSubscriptionKey(c, apiContextEncoded, validatedRequest.requestedApiVersion)) map {
      (response: ApiSubscriptionFieldsResponse) =>
        Right(SubscriptionFieldsId(response.fieldsId))
    }).recover {
      case NonFatal(e) =>
        logger.error(s"Subscriptions fields lookup call failed: ${e.getMessage}", e)
        Left(ErrorResponse.ErrorInternalServerError.XmlResult.withConversationId)
    }
  }

  private def backendCalls[A](subscriptionFieldsId: SubscriptionFieldsId)
                             (implicit validatedRequest: ValidatedFileUploadPayloadRequest[A], hc: HeaderCarrier): Future[Seq[UpscanInitiateResponsePayload]] = {

    val upscanInitiateRequests = validatedRequest.fileUploadRequest.files

    failFastSequence(upscanInitiateRequests)(f => backendCall(subscriptionFieldsId, f))
  }

  private def persist[A](fileDetails: Seq[UpscanInitiateResponsePayload], sfId: SubscriptionFieldsId)
                        (implicit request: ValidatedFileUploadPayloadRequest[A]): Future[Boolean] = {
    val batchFiles = fileDetails.zipWithIndex.map { case (fileDetail, index) =>
      BatchFile(FileReference(UUID.fromString(fileDetail.reference)), None, new URL(fileDetail.uploadRequest.href),
        request.fileUploadRequest.files(index).fileSequenceNo, 1, request.fileUploadRequest.files(index).maybeDocumentType)
    }

    request.fileUploadRequest.maybeFileUploadJourneyId match {
      case None =>
        // same as usual: path not deferred
        fileUploadMetadataRepo.create(metadata(batchFiles, sfId, BatchId(uuidService.uuid()), deferred = false))
      case Some(fileUploadJourneyId) =>
        fileUploadMetadataRepo.fetchByFileUploadJourneyId(fileUploadJourneyId, sfId).flatMap {
          case None =>
            fileUploadMetadataRepo.create(metadata(batchFiles, sfId, BatchId(uuidService.uuid()), 
              Some(fileUploadJourneyId), deferred = true))
          case Some(md) if md.transmittedAt.isDefined =>
            throw new IllegalStateException(s"Already transmitted files exist for fileUploadJourneyId $fileUploadJourneyId")
          case Some(md) =>
            fileUploadMetadataRepo.addFiles(fileUploadJourneyId, sfId, batchFiles).map(_.isDefined)
        }
    }
  }

  private def metadata[A](batchFiles: Seq[BatchFile], sfId: SubscriptionFieldsId, batchId: BatchId,
                          fileUploadJourneyId: Option[FileUploadJourneyId] = None, deferred: Boolean)
                         (using request: ValidatedFileUploadPayloadRequest[A]): FileUploadMetadata =
    FileUploadMetadata(
      request.fileUploadRequest.declarationId,
      extractEori(request.authorisedAs).get,
      sfId,
      batchId,
      request.fileUploadRequest.fileGroupSize.value,
      dateTimeService.nowUtc(),
      batchFiles,
      fileUploadJourneyId,
      deferred = deferred)

  private def serialize(payloads: Seq[UpscanInitiateResponsePayload]): NodeSeq = {

      <FileUploadResponse xmlns="hmrc:fileupload">
        <Files>{payloads.map(payload => Seq[Node](Text("\n          "),
          <File>
            <Reference>{payload.reference}</Reference>
            <UploadRequest>
              <Href>{payload.uploadRequest.href}</Href>
              <Fields>{Seq[NodeSeq](
                toNode("Content-Type", payload.uploadRequest.fields),
                toNode("x-amz-meta-callback-url", payload.uploadRequest.fields),
                toNode("x-amz-date", payload.uploadRequest.fields),
                toNode("x-amz-credential", payload.uploadRequest.fields),
                toNode("x-amz-meta-upscan-initiate-response", payload.uploadRequest.fields),
                toNode("x-amz-meta-upscan-initiate-received", payload.uploadRequest.fields),
                toNode("x-amz-meta-request-id", payload.uploadRequest.fields),
                toNode("x-amz-meta-original-filename", payload.uploadRequest.fields),
                toNode("x-amz-algorithm", payload.uploadRequest.fields),
                toNode("key", payload.uploadRequest.fields),
                toNode("acl", payload.uploadRequest.fields),
                toNode("x-amz-signature", payload.uploadRequest.fields),
                toNode("x-amz-meta-session-id", payload.uploadRequest.fields),
                toNode("x-amz-meta-consuming-service", payload.uploadRequest.fields),
                toNode("policy", payload.uploadRequest.fields),
                toNode("success_action_redirect", payload.uploadRequest.fields),
                toNode("error_action_redirect", payload.uploadRequest.fields))}
              </Fields>
            </UploadRequest>
          </File>)
        )}
        </Files>
      </FileUploadResponse>

  }

  private def toNode(labelName: String, fields: Map[String, String]): NodeSeq = {
    if (fields.contains(labelName)) {
      Seq[Node](Text("\n                "), <a/>.copy(label = labelName, child = Text(fields(labelName))))
    } else {
      NodeSeq.Empty
    }
  }

  private def failFastSequence[A, B](iter: Iterable[A])(fn: A => Future[B]): Future[Seq[B]] =
    iter.foldLeft(Future(Seq.empty[B])) {
      (previousFuture, next) =>
        for {
          previousResults <- previousFuture
          next <- fn(next)
        } yield previousResults :+ next
    }

  private def backendCall[A](subscriptionFieldsId: SubscriptionFieldsId, fileUploadFile: FileUploadFile)
                            (implicit validatedRequest: ValidatedFileUploadPayloadRequest[A], hc: HeaderCarrier) = {
    upscanInitiateConnector.send(
      preparePayload(subscriptionFieldsId, fileUploadFile), validatedRequest.requestedApiVersion)
  }

  private def extractEori(authorisedAs: AuthorisedAs): Option[Eori] = {
    authorisedAs match {
      case nonCsp: NonCsp => Some(nonCsp.eori)
      case fileUploadCsp: Csp => fileUploadCsp.eori
    }
  }

  private def preparePayload[A](subscriptionFieldsId: SubscriptionFieldsId, fileUploadFile: FileUploadFile)
                               (implicit validatedRequest: ValidatedFileUploadPayloadRequest[A]): UpscanInitiatePayload = {

    val upscanInitiatePayload = UpscanInitiatePayload(s"""${config.fileUploadConfig.fileUploadCallbackUrl}/uploaded-file-upscan-notifications/clientSubscriptionId/${subscriptionFieldsId.value}""".stripMargin,
      config.fileUploadConfig.upscanInitiateMaximumFileSize,
      fileUploadFile.successRedirect,
      fileUploadFile.errorRedirect)
    logger.debug(s"Prepared payload for upscan initiate $upscanInitiatePayload")
    upscanInitiatePayload
  }

}
