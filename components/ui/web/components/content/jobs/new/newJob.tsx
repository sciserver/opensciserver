import { FC, useEffect, useMemo, useState } from 'react';
import { useRouter } from 'next/router';
import { useLazyQuery, useMutation } from '@apollo/client';
import { sanitize } from 'dompurify';
import Swal from 'sweetalert2';

import { DataVolume, Domain, Image, Job, UserVolume } from 'src/graphql/typings';
import { CREATE_JOB, JOB_DETAIL_VIEW } from 'src/graphql/jobs';

import { NewComputeSession } from 'components/content/newComputeSession/newComputeSession';
import { LoadingAnimation } from 'components/common/loadingAnimation';
import { JobCreatedModalWording, UnableToAddJobModalWording } from 'src/utils/swalWording';


export const NewJob: FC = () => {

  const router = useRouter();

  const [loadingSubmit, setLoadingSubmit] = useState<boolean>(false);

  const [sessionName, setSessionName] = useState<string>('');
  const [domainChoice, setDomainChoice] = useState<Domain>();
  const [imageChoice, setImageChoice] = useState<Image>();
  const [dataVolumesChoice, setDataVolumesChoice] = useState<DataVolume[]>([]);
  const [userVolumesChoice, setUserVolumesChoice] = useState<UserVolume[]>([]);
  const [command, setCommand] = useState<string>('');
  const [resultsFolderURI, setResultsFolderURI] = useState<string>('');

  const [createJob] = useMutation(CREATE_JOB, {
    onError: () => Swal.fire(UnableToAddJobModalWording as any).then(() => {
      setLoadingSubmit(false);
      return;
    }).catch(Error),
    onCompleted: () => Swal.fire(JobCreatedModalWording as any).then(() => {
      setLoadingSubmit(false);
      router.push('/jobs');
    })
  });

  const [getEditJob, { loading: loadingEditJob, data: dataEditJob }] =
    useLazyQuery(
      JOB_DETAIL_VIEW,
      {
        onError: () => Swal.fire({
          title: 'Unable to load job for editing',
          text: `Please try again.`,
          icon: 'error',
          confirmButtonText: 'OK'
        }).then(() => {
          router.push('/jobs');
        }).catch(Error)
      }
    );

  const submit = () => {

    setLoadingSubmit(true);

    createJob({
      variables: {
        createJobParams: {
          dockerComputeEndpoint: domainChoice!.apiEndpoint,
          dockerImageName: imageChoice!.name,
          resultsFolderURI,
          submitterDID: sessionName,
          scriptURI: '',
          volumeContainers: dataVolumesChoice.map(dv => {
            return { name: dv.name };
          }),
          userVolumes: userVolumesChoice.map(uv => {
            return { userVolumeId: uv.id, needsWriteAccess: uv.allowedActions.includes('write') };
          }),
          command
        }
      }
    });
  };

  // ON MOUNT: if rerunFromJobId is present, load the job details and pre-populate the form
  useEffect(() => {
    if (!router.isReady) {
      return;
    }

    let { rerunFromJobId } = router.query;

    rerunFromJobId = sanitize(rerunFromJobId as string);

    if (rerunFromJobId) {
      getEditJob({ variables: { jobId: rerunFromJobId } });
    }
  // eslint-disable-next-line react-hooks/exhaustive-deps -- fetch when the route is ready; getEditJob is not stable in Apollo 3.7
  }, [router]);

  const editJob = useMemo<Job | undefined>(() => {
    if (dataEditJob && dataEditJob.getJobDetails) {
      return dataEditJob.getJobDetails.job;
    }
    return undefined;
  }, [dataEditJob]);

  return <>
    <NewComputeSession
      isJob
      editJob={editJob}
      sessionName={sessionName}
      setSessionName={setSessionName}
      domainChoice={domainChoice}
      setDomainChoice={setDomainChoice}
      imageChoice={imageChoice}
      setImageChoice={setImageChoice}
      dataVolumesChoice={dataVolumesChoice}
      setDataVolumesChoice={setDataVolumesChoice}
      userVolumesChoice={userVolumesChoice}
      setUserVolumesChoice={setUserVolumesChoice}
      command={command}
      setCommand={setCommand}
      resultsFolderURI={resultsFolderURI}
      setResultsFolderURI={setResultsFolderURI}
      submit={submit}
      loadingSubmit={loadingSubmit}
    />
    <LoadingAnimation backDropIsOpen={loadingEditJob} />
  </>;
};