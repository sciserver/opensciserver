// eslint-disable-next-line import/no-cycle
import { QueryResolvers } from '../generated/typings';

export const queryResolvers: QueryResolvers = {
  getDomains: async (_, { jobs }, { dataSources }) => {
    return dataSources.domainsAPI.getDomains(jobs ?? undefined);
  },
  getDomainByID: async (_, { id }, { dataSources }) => {
    return dataSources.domainsAPI.getDomainByPublisherDID(id);
  }
};