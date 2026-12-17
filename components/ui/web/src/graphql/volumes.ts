import { gql } from '@apollo/client';

export const VOLUMES = gql`
  query volumes{
    getVolumes{
      dataVolumes{
        name
      }
      rootVolumes{
        userVolumes{
          name
          owner
          # TODO: this query is unused and UserVolume has no datasets field, so it would fail if run.
          # eslint-disable-next-line @graphql-eslint/fields-on-correct-type
          datasets{
            name
            logo
            description
            tags
            catalog
            summary
            source
            resources{
              name
              kind
              link  
            }
          }
        }
      }
    }
  }
`;
