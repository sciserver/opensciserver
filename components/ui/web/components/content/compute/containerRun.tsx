import { FC, useContext, useEffect, useMemo, useState } from 'react';
import { useRouter } from 'next/router';
import { useLazyQuery } from '@apollo/client';
import { compact } from 'lodash';
import { sanitize } from 'dompurify';
import { useInterval } from 'usehooks-ts';

import styled from 'styled-components';
import Swal from 'sweetalert2';

import { AppContext, UserContext } from 'context';
import { GET_CONTAINER_ID, PING_CONTAINER } from 'src/graphql/containers';

import { appBarHeight, drawerClosedWidth, drawerOpenWidth } from 'components/common/drawer';
import { LoadingAnimation } from 'components/common/loadingAnimation';
import { bannerHeightVar, netMargin } from 'components/common/layout';


type StyleProps = {
  open: boolean
  appBar: boolean
};

const Styled = styled.div`
  margin-top: ${(props: StyleProps) => props.appBar ? -20 : 0}px;
  margin-left: -${netMargin}px;

  /* Fill the viewport below the app bar (if shown) and banner without scrolling the page.
     The +20px compensates for the negative margin-top above. */
  iframe {
    display: block;
    border: none;
    width: calc(100vw - ${(props: StyleProps) => props.open ? drawerOpenWidth : drawerClosedWidth}px);
    height: calc(100vh - ${(props: StyleProps) => props.appBar ? appBarHeight - 20 : 0}px - var(${bannerHeightVar}, 0px));
  }

  .MuiBackdrop-root {
    z-index: ${({ theme }) => theme.zIndex.drawer + 1};
    background-color: rgb(0,0,0,0.3);
  }

  .loading-div {
    margin-top: -150px;
    display: flex;
    flex-direction: column;
    align-items: center;
  }

  .loading {
    font-weight: bold;
    display:inline-block;
    font-family: monospace;
    font-size: 30px;
    clip-path: inset(0 3ch 0 0);
    animation: l 1s steps(4) infinite;
  }
  
  @keyframes l {
    to {
      clip-path: inset(0 -1ch 0 0)
    }
  }
`;

const userInactivityTimeOut = Number.parseInt(process.env.NEXT_PUBLIC_COMPUTE_USER_INACTIVITY_TIMEOUT || '2400000'); // User inactivity 40 minutes

export const ContainerRun: FC = ({ }) => {

  const router = useRouter();
  const query = router.query;

  // Graphql calls and data
  const [getContainerID, { loading: loadingContainerID, data: dataContainerID, error: errorContainerID }] =
    useLazyQuery(GET_CONTAINER_ID, {
      onError: (error) => {
        if (error.message.toLowerCase().includes('401: unauthorized')) {
          router.push(`/login?callbackURL=${encodeURIComponent(router.asPath)}`);
        }
      }
    });
  const [pingContainer] = useLazyQuery(PING_CONTAINER, { fetchPolicy: 'network-only', nextFetchPolicy: 'network-only' });

  // Context Management
  const { token } = useContext(UserContext);
  const { drawerOpen, setMenuOption, showAppBar, setShowAppBar } = useContext(AppContext);

  // State Management
  const [pingInterval, setPingInterval] = useState<number | null>(Number.parseInt(process.env.NEXT_PUBLIC_COMPUTE_PING_INTERVAL || '300000')); //Try pinging container every 5 minutes
  const [containerId, setContainerId] = useState<string>();
  const [userLastActivity, setUserLastActivity] = useState<number>(() => Date.now());
  const [path, setPath] = useState<string>('/');
  const [loadingIframe, setLoadingIframe] = useState<boolean>(false);

  const globalLoading = useMemo(() => {
    if (router.isReady) {
      return loadingContainerID || loadingIframe;
    }
    return true;
  }, [loadingContainerID, loadingIframe, router]);

  // ON MOUNT: UI config. The session interface fills the viewport, so hide the app bar
  // while it is mounted and restore it on unmount. The drawer keeps its own toggle and logo.
  useEffect(() => {
    setMenuOption('compute');
    setShowAppBar(false);
    return () => setShowAppBar(true);
  }, [setMenuOption, setShowAppBar]);

  // ON MOUNT: API calling
  useEffect(() => {
    if (!router.isReady) {
      return;
    }

    let { img, dom, dvs, uvs, p } = query;

    img = sanitize(img as string);
    dom = sanitize(dom as string);
    dvs = compact(sanitize((dvs as string))?.split(',') || []);
    uvs = compact(sanitize((uvs as string))?.split(',') || []);

    if (p) {
      p = sanitize(p as string);
      // eslint-disable-next-line react-hooks/set-state-in-effect -- part of the one-time container request below
      setPath(p);
    }

    getContainerID({
      variables: {
        containerParams:
        {
          imageName: img,
          domainId: dom,
          dataVolumeIds: dvs,
          userVolumeIds: uvs
        }
      }
    });
  // eslint-disable-next-line react-hooks/exhaustive-deps -- runs when the route is ready; getContainerID is not stable in Apollo 3.7 and re-running would request duplicate sessions
  }, [router]);

  const showReloadModal = () => {
    Swal.fire({
      title: 'Session Expired',
      text: 'Your session has expired. In order to continue, you need to reload this page. Please refresh the page to resume your session.',
      icon: 'warning',
      confirmButtonText: 'Reload',
      allowOutsideClick: false,
      allowEscapeKey: false
    }).then(() => {
      router.reload();
      return;
    }).catch(Error);
  };

  // Listening for errors in the getContainerID query
  useEffect(() => {
    if (errorContainerID && !errorContainerID.message.toLowerCase().includes('401: unauthorized')) {
      Swal.fire({
        icon: 'error',
        title: 'Error creating container',
        text: errorContainerID.message
      }).then(() => {}).catch(Error);
    }
  }, [errorContainerID]);

  const checkTimeSinceLastActive = async () => {

    console.info(`Checking activity @${new Date()}`);
    const timeSinceLastActivity = Date.now() - userLastActivity;

    if (pingInterval && timeSinceLastActivity < pingInterval) {
      console.info(`Recent activity detected for container ${containerId}: last active ${timeSinceLastActivity} ms ago, interval ${pingInterval} ms`);
      pingContainer({ variables: { containerId } });
      return;
    }
    console.info(`No user activity detected in the past ${pingInterval! / 60_000} minutes`);
    if (timeSinceLastActivity >= userInactivityTimeOut) {
      // pingInterval set to null to stop interval 
      setPingInterval(null);
      showReloadModal();
    }
  };

  // Javascript's built in setInterval function doesn't work with React's 
  // rendering strategies. useInterval React hook is used instead.
  useInterval(() => checkTimeSinceLastActive(), pingInterval);

  const trackUserActivity = () => {
    const iframe: HTMLIFrameElement | null = document.querySelector('#container-iframe');
    if (iframe) {
      iframe.contentWindow!.addEventListener('mousemove', () => setUserLastActivity(Date.now()));
      iframe.contentWindow!.addEventListener('keydown', () => setUserLastActivity(Date.now()));
    }
    addEventListener('mousemove', () => setUserLastActivity(Date.now()));
    addEventListener('keydown', () => setUserLastActivity(Date.now()));
  };

  const containerURL = useMemo<string>(() => {
    if (dataContainerID) {
      // eslint-disable-next-line react-hooks/set-state-in-render -- TODO: side effect inside useMemo; move to an effect once it can be tested against a running backend
      setContainerId(dataContainerID.getContainerID);
      // eslint-disable-next-line react-hooks/set-state-in-render -- TODO: see above
      setLoadingIframe(true);

      const url = new URL(`${process.env.NEXT_PUBLIC_NOTEBOOKS_URL}/go`);
      url.searchParams.append('id', dataContainerID.getContainerID);
      url.searchParams.append('path', path);
      url.searchParams.append('token', token);

      return decodeURIComponent(url.toString());
    }

    return '';
  // eslint-disable-next-line react-hooks/exhaustive-deps -- recomputed only when the container id arrives; a token or path change must not reload the iframe
  }, [dataContainerID]);

  useEffect(() => {
    if (containerURL) {
      trackUserActivity();
    }
  }, [containerURL]);

  return <Styled {...{ open: drawerOpen, appBar: showAppBar }}>
    <iframe
      id="container-iframe"
      src={containerURL}
      title="Container rendering"
      onLoad={() => setLoadingIframe(false)}
    />
    {globalLoading &&
      <LoadingAnimation backDropIsOpen={globalLoading} />
    }
  </Styled>;
};